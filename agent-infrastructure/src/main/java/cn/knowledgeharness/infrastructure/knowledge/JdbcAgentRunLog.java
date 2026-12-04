package cn.knowledgeharness.infrastructure.knowledge;

import cn.knowledgeharness.knowledge.catalog.KnowledgeCatalog;
import cn.knowledgeharness.knowledge.catalog.KnowledgeException;
import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.PublicationCommand;
import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.PublicationView;
import cn.knowledgeharness.runtime.AgentCheckpoints;
import cn.knowledgeharness.runtime.AgentConversations;
import cn.knowledgeharness.runtime.AgentRunLog;
import cn.knowledgeharness.retrieval.SearchModel.Snapshot;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.CONFLICT;
import static cn.knowledgeharness.runtime.AgentModel.*;

@Repository
class JdbcAgentRunLog implements AgentRunLog, AgentCheckpoints {
    static final String ALL_TASK_SCOPES_VISIBLE = """
            AND NOT EXISTS (
                SELECT 1 FROM unnest(t.scope_keys) AS target(key)
                WHERE target.key <> 'GLOBAL' AND NOT EXISTS (SELECT 1 FROM (
            """ + JdbcAccess.VISIBLE_SPACES + """
                ) allowed WHERE allowed.project_key=target.key)
            )
            """;

    private static final String TASK_VIEW = """
            SELECT t.id,t.original_query,t.project_key,t.status,t.state_version,t.publication_revision,
                t.checkpoint::text,t.result::text,u.login_subject AS requester,t.current_followup_id,t.as_of,t.scope_explicit,
                f.kind,f.status AS followup_status,f.prompt,f.created_at,f.expires_at,assignee.login_subject AS assignee
            FROM agent_task t JOIN app_user u ON u.id=t.user_id
            JOIN (""" + JdbcAccess.VISIBLE_SPACES + """
            ) a ON a.project_key IS NOT DISTINCT FROM t.project_key
            LEFT JOIN agent_followup f ON f.id=t.current_followup_id
            LEFT JOIN app_user assignee ON assignee.id=f.assignee_id
            """;

    private final JdbcClient jdbc;
    private final KnowledgeCatalog catalog;
    private final ObjectMapper json;
    private final int leaseSeconds;

    JdbcAgentRunLog(JdbcClient jdbc, KnowledgeCatalog catalog, ObjectMapper json,
                    @Value("${harness.agent.run-lease-seconds:120}") int leaseSeconds) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.json = json;
        this.leaseSeconds = Math.max(60, leaseSeconds);
    }

    @Override
    public void start(UUID taskId, String subject, String question, String projectKey, Snapshot snapshot,
                      Checkpoint checkpoint, boolean scopeExplicit) {
        int inserted = jdbc.sql("""
                INSERT INTO agent_task (id,user_id,project_key,original_query,as_of,status,publication_revision,
                    checkpoint,scope_explicit,run_attempts,run_lease_until)
                SELECT :task,a.actor_id,:project,:question,:asOf,'RUNNING',:revision,CAST(:checkpoint AS jsonb),
                    :explicit,1,now()+make_interval(secs=>:leaseSeconds) FROM (
                """ + JdbcAccess.VISIBLE_SPACES + """
                ) a WHERE a.project_key IS NOT DISTINCT FROM CAST(:project AS text)
                """).param("task", taskId).param("subject", subject).param("question", question)
                .param("project", projectKey).param("asOf", snapshot.asOf()).param("revision", snapshot.revision())
                .param("checkpoint", encode(checkpoint)).param("explicit", scopeExplicit).param("leaseSeconds", leaseSeconds).update();
        if (inserted != 1) {
            throw KnowledgeException.notFound();
        }
    }

    @Override
    @Transactional
    public void append(UUID taskId, String subject, String question, String projectKey, Snapshot snapshot,
                       Checkpoint checkpoint, boolean scopeExplicit, UUID conversationId, long expectedTurn,
                       boolean contextRequested) {
        long lastTurn = jdbc.sql("""
                SELECT c.last_turn FROM agent_conversation c JOIN app_user u ON u.id=c.user_id
                WHERE c.id=:conversation AND u.enabled AND u.login_subject=:subject
                FOR UPDATE OF c
                """).param("conversation", conversationId).param("subject", subject).query(Long.class).optional()
                .orElseThrow(KnowledgeException::notFound);
        if (lastTurn != expectedTurn) {
            throw new KnowledgeException(CONFLICT, "This conversation has a newer turn. Refresh it before sending again.");
        }
        if (jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM agent_task
                  WHERE conversation_id=:conversation AND turn_no=:lastTurn AND status='RUNNING')
                """).param("conversation", conversationId).param("lastTurn", lastTurn).query(Boolean.class).single()) {
            throw new KnowledgeException(CONFLICT, "The previous turn is still running. Refresh it before sending again.");
        }
        start(taskId, subject, question, projectKey, snapshot, checkpoint, scopeExplicit);
        jdbc.sql("""
                UPDATE agent_task SET conversation_id=:conversation,turn_no=:turn,context_requested=:requested,
                  context_task_id=(SELECT CASE WHEN COALESCE(jsonb_array_length(previous.checkpoint->'replies'),0)>0
                                      THEN previous.id ELSE COALESCE(previous.context_task_id,previous.id) END
                    FROM agent_task previous
                    WHERE :requested AND previous.conversation_id=:conversation AND previous.turn_no=:lastTurn
                      AND previous.result_status IN ('ANSWERED','PARTIAL','WAITING_CONFIRMATION')
                      AND cardinality(previous.scope_keys)=0
                      AND (NOT :explicit OR previous.project_key IS NOT DISTINCT FROM CAST(:project AS text)))
                WHERE id=:task
                """).param("conversation", conversationId).param("turn", lastTurn + 1).param("lastTurn", lastTurn)
                .param("requested", contextRequested).param("explicit", scopeExplicit).param("project", projectKey)
                .param("task", taskId).update();
        jdbc.sql("""
                UPDATE agent_conversation SET last_turn=:turn,updated_at=now() WHERE id=:conversation
                """).param("turn", lastTurn + 1).param("conversation", conversationId).update();
    }

    @Override
    public AgentConversations.Context conversationContext(UUID taskId, String subject) {
        return jdbc.sql("""
                WITH visible AS MATERIALIZED (
                """ + JdbcAccess.VISIBLE_SPACES + """
                )
                SELECT t.context_requested, v.project_key, CASE WHEN v.space_id IS NOT NULL THEN
                  left(concat_ws(E'\\n',source.original_query,
                    (SELECT string_agg(reply,E'\\n') FROM jsonb_array_elements_text(
                      COALESCE(source.checkpoint->'replies','[]'::jsonb)) AS r(reply))),900) END AS topic
                FROM agent_task t JOIN app_user u ON u.id=t.user_id AND u.enabled AND u.login_subject=:subject
                LEFT JOIN agent_task source ON source.id=t.context_task_id
                LEFT JOIN visible v ON v.project_key IS NOT DISTINCT FROM source.project_key AND source.id IS NOT NULL
                WHERE t.id=:task AND t.conversation_id IS NOT NULL
                """).param("task", taskId).param("subject", subject)
                .query((rs, row) -> new AgentConversations.Context(rs.getBoolean("context_requested"),
                        rs.getString("project_key"), rs.getString("topic"))).optional()
                .orElse(AgentConversations.Context.NONE);
    }

    @Override
    public void step(UUID taskId, long version, String node, String outcome, long elapsedMs) {
        int changed = jdbc.sql("""
                WITH next_event AS (
                  UPDATE agent_task SET last_event_sequence = last_event_sequence + 1,
                      run_lease_until=now()+make_interval(secs=>:leaseSeconds)
                  WHERE id=:task AND state_version=:version AND status='RUNNING' AND run_lease_until>now()
                  RETURNING id,last_event_sequence
                ) INSERT INTO agent_event (task_id,sequence,node,outcome,elapsed_ms)
                SELECT id,last_event_sequence,:node,:outcome,:elapsed FROM next_event
                """).param("task", taskId).param("node", node).param("outcome", outcome)
                .param("elapsed", elapsedMs).param("version", version).param("leaseSeconds", leaseSeconds).update();
        if (changed != 1) throw stale();
    }

    @Override
    public void finish(UUID taskId, long version, String outcome, Long revision) {
        String status = switch (outcome) {
            case "NEEDS_INPUT" -> "NEEDS_INPUT";
            case "UNAVAILABLE", "FAILED" -> "FAILED";
            default -> "COMPLETED";
        };
        jdbc.sql("""
                WITH finished AS (
                  UPDATE agent_task SET status = :status,result_status = :outcome,publication_revision = :revision,
                    state_version = state_version + 1,
                    finished_at = now(),run_lease_until=NULL,last_event_sequence=last_event_sequence+1
                  WHERE id=:task AND state_version=:version AND status='RUNNING' AND run_lease_until>now()
                  RETURNING id,last_event_sequence
                ) INSERT INTO agent_event (task_id,sequence,node,outcome,elapsed_ms)
                SELECT id,last_event_sequence,'complete',:outcome,0 FROM finished
                """).param("task", taskId).param("status", status).param("outcome", outcome)
                .param("revision", revision).param("version", version).update();
    }

    @Override
    public List<Event> events(UUID taskId, String subject, long afterSequence) {
        if (afterSequence < 0) {
            throw new KnowledgeException(KnowledgeException.Kind.INVALID_REQUEST, "Event sequence cannot be negative.");
        }
        String ownedTask = """
                WITH owned AS (
                  SELECT t.id FROM agent_task t JOIN (
                """ + JdbcAccess.VISIBLE_SPACES + """
                  ) a ON a.actor_id = t.user_id AND a.project_key IS NOT DISTINCT FROM t.project_key
                  WHERE t.id = :task
                """ + ALL_TASK_SCOPES_VISIBLE + """
                )
                """;
        return jdbc.sql(ownedTask + """
                SELECT e.sequence,e.node,e.outcome,e.elapsed_ms,e.occurred_at
                FROM owned LEFT JOIN agent_event e ON e.task_id = owned.id AND e.sequence > :afterSequence
                ORDER BY e.sequence
                """).param("task", taskId).param("subject", subject).param("afterSequence", afterSequence)
                .query(result -> {
                    if (!result.next()) throw KnowledgeException.notFound();
                    var events = new java.util.ArrayList<Event>();
                    do {
                        long sequence = result.getLong("sequence");
                        if (!result.wasNull()) {
                            events.add(new Event(sequence, result.getString("node"), result.getString("outcome"),
                                    result.getLong("elapsed_ms"), result.getObject("occurred_at", OffsetDateTime.class)));
                        }
                    } while (result.next());
                    return List.copyOf(events);
                });
    }

    @Override
    public SavedTask load(UUID taskId, String actor, boolean review) {
        return task(taskId, actor, review, false);
    }

    private SavedTask task(UUID taskId, String actor, boolean review, boolean lock) {
        String access = review ? "a.can_publish AND EXISTS (SELECT 1 FROM agent_followup history "
                + "WHERE history.task_id=t.id AND history.kind='CONFIRMATION')" : "a.actor_id=t.user_id";
        return jdbc.sql(TASK_VIEW + " WHERE t.id=:task AND " + access + " " + ALL_TASK_SCOPES_VISIBLE + (lock ? " FOR UPDATE OF t" : ""))
                .param("task", taskId).param("subject", actor).query(this::mapTask).optional()
                .orElseThrow(KnowledgeException::notFound);
    }

    @Override
    @Transactional
    public Optional<SavedTask> claimExpired() {
        jdbc.sql("""
                WITH exhausted AS (
                    UPDATE agent_task SET status='FAILED',result_status='RECOVERY_EXHAUSTED',run_lease_until=NULL,
                        finished_at=now(),state_version=state_version+1,last_event_sequence=last_event_sequence+1
                    WHERE status='RUNNING' AND run_lease_until<=now()
                        AND (run_attempts>=3 OR checkpoint IS NULL OR publication_revision IS NULL)
                    RETURNING id,last_event_sequence
                )
                INSERT INTO agent_event(task_id,sequence,node,outcome,elapsed_ms)
                SELECT id,last_event_sequence,'complete','RECOVERY_EXHAUSTED',0 FROM exhausted
                """).update();
        return jdbc.sql("""
                WITH pending AS (
                    SELECT id FROM agent_task WHERE status='RUNNING' AND run_lease_until<=now()
                        AND run_attempts<3 AND checkpoint IS NOT NULL AND publication_revision IS NOT NULL
                    ORDER BY run_lease_until,id LIMIT 1 FOR UPDATE SKIP LOCKED
                ), claimed AS (
                    UPDATE agent_task t SET run_attempts=run_attempts+1,state_version=state_version+1,
                        last_event_sequence=last_event_sequence+1,run_lease_until=now()+make_interval(secs=>:leaseSeconds)
                    FROM pending WHERE t.id=pending.id RETURNING t.*
                ), logged AS (
                    INSERT INTO agent_event(task_id,sequence,node,outcome,elapsed_ms)
                    SELECT id,last_event_sequence,'execution_recovered','LEASE_RECLAIMED',0 FROM claimed
                )
                SELECT claimed.*,u.login_subject FROM claimed JOIN app_user u ON u.id=claimed.user_id
                """).param("leaseSeconds", leaseSeconds).query((rs, row) -> new SavedTask(rs.getObject("id", UUID.class),
                    rs.getString("login_subject"), rs.getString("original_query"), rs.getString("project_key"),
                    rs.getString("status"), rs.getLong("state_version"), rs.getLong("publication_revision"),
                    decode(rs.getString("checkpoint"), Checkpoint.class), null, null,
                    rs.getObject("as_of", OffsetDateTime.class), rs.getBoolean("scope_explicit"))).optional();
    }

    @Override
    @Transactional
    public void save(UUID taskId, long expectedVersion, Checkpoint checkpoint, Answer answer, FollowUpDraft draft) {
        String subject = jdbc.sql("""
                SELECT u.login_subject FROM agent_task t JOIN app_user u ON u.id=t.user_id
                WHERE t.id=:task AND t.status='RUNNING' AND t.state_version=:version AND t.run_lease_until>now()
                FOR UPDATE OF t
                """).param("task", taskId).param("version", expectedVersion).query(String.class).optional()
                .orElseThrow(JdbcAgentRunLog::stale);
        var visible = catalog.visibleSpaces(subject).stream()
                .map(space -> space.projectKey() == null ? "GLOBAL" : space.projectKey()).toList();
        if (!visible.contains(answer.projectKey() == null ? "GLOBAL" : answer.projectKey())
                || !visible.containsAll(answer.projectKeys())) throw KnowledgeException.notFound();
        String status = switch (answer.status()) {
            case WAITING_CLARIFICATION, WAITING_CONFIRMATION -> answer.status().name();
            case UNAVAILABLE -> "FAILED";
            default -> "COMPLETED";
        };
        if (draft != null) {
            jdbc.sql("""
                    INSERT INTO agent_followup (id,task_id,kind,prompt,assignee_id)
                    SELECT :id,t.id,:kind,:prompt,
                      CASE WHEN :kind='CLARIFICATION' THEN t.user_id ELSE (
                        SELECT a.id FROM app_user a JOIN knowledge_space s
                          ON s.project_key IS NOT DISTINCT FROM CAST(:project AS text)
                        LEFT JOIN project_member pm ON pm.space_id=s.id AND pm.user_id=a.id AND pm.enabled
                        WHERE a.enabled AND (pm.role='OWNER' OR (s.scope='GLOBAL' AND a.team_role='KNOWLEDGE_ADMIN'))
                        ORDER BY a.login_subject LIMIT 1
                      ) END
                    FROM agent_task t WHERE t.id=:task
                    """).param("id", draft.id()).param("kind", draft.kind()).param("prompt", draft.prompt())
                    .param("task", taskId).param("project", answer.projectKey()).update();
        }
        int inserted = jdbc.sql("""
                WITH saved AS (
                  UPDATE agent_task SET status=:status,result_status=:outcome,publication_revision=:revision,
                    project_key=:project,as_of=:asOf,run_lease_until=NULL,
                    scope_keys=ARRAY(SELECT jsonb_array_elements_text(CAST(:scopes AS jsonb))),
                    state_version=state_version+1,checkpoint=CAST(:checkpoint AS jsonb),result=CAST(:result AS jsonb),
                    current_followup_id=:followup,last_event_sequence=last_event_sequence+1,
                    finished_at=CASE WHEN :waiting THEN NULL ELSE now() END
                  WHERE id=:task AND status='RUNNING' AND state_version=:version RETURNING id,last_event_sequence
                ) INSERT INTO agent_event (task_id,sequence,node,outcome,elapsed_ms)
                SELECT id,last_event_sequence,:node,:outcome,0 FROM saved
                """).param("task", taskId).param("status", status).param("outcome", answer.status().name())
                .param("project", answer.projectKey()).param("asOf", answer.asOf()).param("scopes", encode(answer.projectKeys()))
                .param("revision", answer.publicationRevision()).param("version", expectedVersion)
                .param("checkpoint", encode(checkpoint)).param("result", encode(answer))
                .param("followup", answer.followUpId()).param("waiting", status.startsWith("WAITING_"))
                .param("node", status.startsWith("WAITING_") ? "checkpoint" : "complete").update();
        if (inserted != 1) {
            throw stale();
        }
    }

    @Override
    public boolean replayed(UUID taskId, String actor, String requestKey, String fingerprint) {
        var saved = jdbc.sql("""
                SELECT r.fingerprint FROM agent_input_receipt r JOIN app_user a ON a.id=r.actor_id
                WHERE r.task_id=:task AND a.login_subject=:actor AND a.enabled AND r.request_key=:key
                """).param("task", taskId).param("actor", actor).param("key", requestKey).query(String.class).optional();
        if (saved.isPresent() && !saved.get().equals(fingerprint)) {
            throw new KnowledgeException(CONFLICT, "The idempotency key was used for a different input.");
        }
        return saved.isPresent();
    }

    @Override
    @Transactional
    public boolean resume(SavedTask prior, String actor, boolean reviewer, long expectedVersion, String key,
                          String fingerprint, String project, Checkpoint checkpoint, String action, String reason,
                          Publication publication) {
        var task = task(prior.taskId(), actor, reviewer, true);
        if (replayed(task.taskId(), actor, key, fingerprint)) {
            return false;
        }
        String wait = reviewer ? "WAITING_CONFIRMATION" : "WAITING_CLARIFICATION";
        if (task.version() != expectedVersion || !wait.equals(task.status()) || task.followUp() == null) {
            throw stale();
        }
        boolean expired = jdbc.sql("SELECT now() >= expires_at FROM agent_followup WHERE id=:id")
                .param("id", task.followUp().id()).query(Boolean.class).single();
        if (expired) {
            throw new KnowledgeException(CONFLICT, "The follow-up has expired. Start a new question with the available evidence.");
        }
        // A clarification can select a different scope for the first time; recheck it while applying the input.
        boolean visible = jdbc.sql("SELECT EXISTS (SELECT 1 FROM (" + JdbcAccess.VISIBLE_SPACES + """
                ) x WHERE x.project_key IS NOT DISTINCT FROM CAST(:project AS text))
                """).param("subject", task.subject()).param("project", project).query(Boolean.class).single();
        if (!visible) {
            throw KnowledgeException.notFound();
        }
        long revision = publication == null ? task.revision() : publishFromReview(actor, task, publication).revision();
        jdbc.sql("""
                INSERT INTO agent_input_receipt (task_id,actor_id,request_key,fingerprint,action,reason,followup_id)
                SELECT :task,id,:key,:fingerprint,:action,:reason,:followup FROM app_user WHERE login_subject=:actor
                """).param("task", task.taskId()).param("actor", actor).param("key", key)
                .param("fingerprint", fingerprint).param("action", action).param("reason", reason)
                .param("followup", task.followUp().id()).update();
        jdbc.sql("UPDATE agent_followup SET status='RESOLVED' WHERE id=:id").param("id", task.followUp().id()).update();
        jdbc.sql("""
                WITH resumed AS (
                  UPDATE agent_task SET status='RUNNING',state_version=state_version+1,checkpoint=CAST(:checkpoint AS jsonb),
                    result=NULL,result_status=NULL,current_followup_id=NULL,project_key=:project,last_event_sequence=last_event_sequence+1,
                    scope_explicit=NOT :scopeNeeded,
                    as_of=CASE WHEN :published THEN COALESCE(CAST(:requestedAt AS timestamptz),now()) ELSE as_of END,
                    publication_revision=:revision,
                    run_attempts=1,run_lease_until=now()+make_interval(secs=>:leaseSeconds)
                  WHERE id=:task RETURNING id,last_event_sequence
                ) INSERT INTO agent_event (task_id,sequence,node,outcome,elapsed_ms)
                SELECT id,last_event_sequence,'input_accepted',:action,0 FROM resumed
                """).param("task", task.taskId()).param("project", project).param("checkpoint", encode(checkpoint))
                .param("action", action).param("requestedAt", checkpoint.requestedTime()).param("scopeNeeded", checkpoint.scopeNeeded())
                .param("published", publication != null).param("revision", revision).param("leaseSeconds", leaseSeconds).update();
        return true;
    }

    private PublicationView publishFromReview(String actor, SavedTask task, Publication publication) {
        var candidates = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM rule_version rv
                  JOIN rule_definition d ON d.id=rv.rule_definition_id
                  JOIN document_version v ON v.id=rv.source_version_id JOIN knowledge_space s ON s.id=v.space_id
                  WHERE rv.id=:rule AND v.id=:version AND v.document_id=:document AND d.rule_key=:ruleKey
                    AND s.project_key IS NOT DISTINCT FROM CAST(:project AS text) AND rv.evidence_role='PROPOSED'
                    AND v.authority='OFFICIAL_POLICY' AND rv.review_status IN ('PENDING','APPROVED'))
                """).param("rule", publication.ruleVersionId()).param("version", publication.versionId())
                .param("document", publication.documentId()).param("ruleKey", task.checkpoint().ruleKey())
                .param("project", task.project()).query(Boolean.class).single();
        if (!candidates) {
            throw new KnowledgeException(CONFLICT, "Confirmation needs an eligible official rule source for the same project and key.");
        }
        return catalog.publish(actor, publication.documentId(), publication.versionId(), new PublicationCommand(
                publication.expectedRevision(), publication.effectiveFrom(), publication.effectiveTo(),
                List.of(publication.ruleVersionId()), false));
    }

    @Override
    public List<TaskView> inbox(String subject) {
        return jdbc.sql(TASK_VIEW + """
                WHERE a.can_publish AND f.status='OPEN' AND f.expires_at > now() AND f.kind IN ('CONFIRMATION','MATERIAL')
                """ + ALL_TASK_SCOPES_VISIBLE + """
                ORDER BY f.created_at DESC LIMIT 100
                """).param("subject", subject).query((rs, n) -> {
                    var task = mapTask(rs, n);
                    return new TaskView(task.taskId(), task.status(), task.version(), task.question(), task.project(),
                            task.revision(), task.followUp(), null);
                }).list();
    }

    @Override
    public List<TaskSummary> history(String subject) {
        return jdbc.sql("""
                SELECT t.id,t.status,t.original_query,t.project_key,t.created_at,t.conversation_id FROM agent_task t JOIN (
                """ + JdbcAccess.VISIBLE_SPACES + """
                ) a ON a.actor_id=t.user_id AND a.project_key IS NOT DISTINCT FROM t.project_key WHERE true
                """ + ALL_TASK_SCOPES_VISIBLE + """
                ORDER BY t.created_at DESC,t.id DESC LIMIT 50
                """).param("subject", subject).query((rs, row) -> new TaskSummary(rs.getObject("id", UUID.class),
                rs.getString("status"), rs.getString("original_query"), rs.getString("project_key"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("conversation_id", UUID.class))).list();
    }

    private SavedTask mapTask(ResultSet rs, int row) throws SQLException {
        var id = rs.getObject("current_followup_id", UUID.class);
        var followUp = id == null ? null : new FollowUp(id, rs.getString("kind"), rs.getString("followup_status"),
                rs.getString("project_key"), rs.getString("assignee"), rs.getString("prompt"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("expires_at", OffsetDateTime.class));
        return new SavedTask(rs.getObject("id", UUID.class), rs.getString("requester"), rs.getString("original_query"),
                rs.getString("project_key"), rs.getString("status"), rs.getLong("state_version"),
                rs.getObject("publication_revision", Long.class), decode(rs.getString("checkpoint"), Checkpoint.class),
                followUp, decode(rs.getString("result"), Answer.class), rs.getObject("as_of", OffsetDateTime.class),
                rs.getBoolean("scope_explicit"));
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Could not encode agent checkpoint", invalid);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return value == null ? null : json.readValue(value, type);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Could not decode agent checkpoint", invalid);
        }
    }

    private static KnowledgeException stale() {
        return new KnowledgeException(CONFLICT, "The task state changed. Reload the current version before resuming.");
    }
}
