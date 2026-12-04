package cn.knowledgeharness.infrastructure.knowledge;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class LocalIdentityStore {

    private final JdbcClient jdbc;

    public LocalIdentityStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Credential> credential(String subject) {
        return jdbc.sql("""
                SELECT login_subject,password_hash,enabled FROM app_user
                WHERE login_subject = :subject AND password_hash IS NOT NULL
                """).param("subject", subject).query((rs, row) -> new Credential(rs.getString("login_subject"),
                        rs.getString("password_hash"), rs.getBoolean("enabled"))).optional();
    }

    @Transactional
    public void provisionDemo(String ownerHash, String analystHash, String otherHash) {
        UUID projectA = project("A", "示例项目 A");
        UUID projectB = project("B", "示例项目 B");
        UUID owner = account("demo-owner", "示例负责人", "KNOWLEDGE_ADMIN", ownerHash);
        UUID analyst = account("demo-analyst", "示例项目 A 读者", "MEMBER", analystHash);
        UUID other = account("demo-other", "示例项目 B 读者", "MEMBER", otherHash);
        membership(projectA, owner, "OWNER");
        membership(projectB, owner, "OWNER");
        membership(projectA, analyst, "VIEWER");
        membership(projectB, other, "VIEWER");
    }

    private UUID project(String key, String title) {
        jdbc.sql("""
                INSERT INTO knowledge_space (id,scope,project_key,display_name)
                VALUES (:id,'PROJECT',:key,:name) ON CONFLICT (project_key) DO NOTHING
                """).param("id", UUID.randomUUID()).param("key", key).param("name", title).update();
        return jdbc.sql("SELECT id FROM knowledge_space WHERE project_key = :key")
                .param("key", key).query(UUID.class).single();
    }

    private UUID account(String subject, String name, String role, String passwordHash) {
        jdbc.sql("""
                INSERT INTO app_user (id,login_subject,display_name,team_role,password_hash)
                VALUES (:id,:subject,:name,:role,:hash) ON CONFLICT (login_subject) DO NOTHING
                """).param("id", UUID.randomUUID()).param("subject", subject).param("name", name)
                .param("role", role).param("hash", passwordHash).update();
        return jdbc.sql("SELECT id FROM app_user WHERE login_subject = :subject")
                .param("subject", subject).query(UUID.class).single();
    }

    private void membership(UUID space, UUID user, String role) {
        jdbc.sql("""
                INSERT INTO project_member (space_id,user_id,role)
                VALUES (:space,:user,:role) ON CONFLICT (space_id,user_id) DO NOTHING
                """).param("space", space).param("user", user).param("role", role).update();
    }

    public record Credential(String subject, String passwordHash, boolean enabled) {
    }
}
