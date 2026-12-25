package com.eric.governanceApi.governanceApi.shared.web;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import software.amazon.awssdk.core.exception.SdkClientException;

// A mistake in the request is the caller's error (4xx); only a failure of ours is a 500
class InvalidRequestTest {

    @RestController
    static class Sample {
        @GetMapping("/sample")
        String read(@RequestParam int minutes) {
            if (minutes < 0) throw new IllegalStateException("internal detail");
            return "ok";
        }

        @PostMapping(value = "/sample", consumes = "application/json")
        String write(@RequestBody Map<String, String> body) {
            return "ok";
        }

        @GetMapping("/stored")
        String stored() {
            throw SdkClientException.create("Unable to execute HTTP request: minio");
        }

        @PostMapping("/upload")
        String upload(@RequestParam MultipartFile file) {
            return "ok";
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Sample())
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void missingParameterIs400() throws Exception {
        mvc.perform(get("/sample")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
    }

    @Test
    void parameterOfTheWrongTypeIs400() throws Exception {
        mvc.perform(get("/sample").param("minutes", "abc")).andExpect(status().isBadRequest());
    }

    @Test
    void unreadableBodyIs400() throws Exception {
        mvc.perform(post("/sample").contentType(MediaType.APPLICATION_JSON).content("{")).andExpect(status().isBadRequest());
    }

    @Test
    void uploadWithoutMultipartIs400() throws Exception {
        mvc.perform(post("/upload").contentType(MediaType.TEXT_PLAIN).content("x")).andExpect(status().isBadRequest());
    }

    @Test
    void wrongMethodIs405AndSaysWhichAreAllowed() throws Exception {
        mvc.perform(delete("/sample")).andExpect(status().isMethodNotAllowed())
                .andExpect(header().exists("Allow"))
                .andExpect(jsonPath("$.error.code").value("METHOD_NOT_ALLOWED"));
    }

    @Test
    void wrongContentTypeIs415() throws Exception {
        mvc.perform(post("/sample").contentType(MediaType.TEXT_PLAIN).content("x")).andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.error.code").value("UNSUPPORTED_MEDIA_TYPE"));
    }

    // The file store out of reach is not a bug: 503, and the internal address stays in the log
    @Test
    void theFileStoreOutOfReachIs503() throws Exception {
        mvc.perform(get("/stored")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("STORAGE_UNAVAILABLE"))
                .andExpect(content().string(not(containsString("minio"))));
    }

    @Test
    void aFailureOfOursIsStill500() throws Exception {
        mvc.perform(get("/sample").param("minutes", "-1")).andExpect(status().isInternalServerError());
    }
}
