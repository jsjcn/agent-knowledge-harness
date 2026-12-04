package cn.knowledgeharness.web;

import cn.knowledgeharness.knowledge.storage.ObjectStorageUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ApiExceptionHandlerTest {

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new TestController())
            .setControllerAdvice(new ApiExceptionHandler())
            .build();

    @Test
    void invalidInputReturnsStandardProblem() throws Exception {
        mvc.perform(get("/probe/input").param("count", "bad"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("HTTP_400"));
    }

    @Test
    void storageFailureReturnsSanitizedServiceUnavailable() throws Exception {
        mvc.perform(get("/probe/storage"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("STORAGE_UNAVAILABLE"))
                .andExpect(jsonPath("$.detail").value("Document storage is temporarily unavailable."));
    }

    @Test
    void unexpectedFailureReturnsSanitizedInternalError() throws Exception {
        mvc.perform(get("/probe/unexpected"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.detail").value("The request could not be completed."));
    }

    @RestController
    static class TestController {

        @GetMapping("/probe/input")
        int input(@RequestParam int count) {
            return count;
        }

        @GetMapping("/probe/storage")
        void storage() {
            throw new ObjectStorageUnavailableException(new IllegalStateException("private storage detail"));
        }

        @GetMapping("/probe/unexpected")
        void unexpected() {
            throw new IllegalStateException("private exception detail");
        }
    }
}
