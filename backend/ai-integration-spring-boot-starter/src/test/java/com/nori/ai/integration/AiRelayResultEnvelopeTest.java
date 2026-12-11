package com.nori.ai.integration;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.nori.ai.integration.config.AiIntegrationProperties.BrowserCredential;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AiRelayResultEnvelopeTest {
    @TempDir Path directory;

    @Test
    void preservesResultErrorCodeBytes() throws Exception {
        assertRelayed("d3b6f712-a84d-42d3-b9e7-a4e03c3cc8c2", """
                {
                  "jobId": "d3b6f712-a84d-42d3-b9e7-a4e03c3cc8c2",
                  "jobStatus": "PARTIAL",
                  "createdAt": "2026-12-11T00:00:00Z",
                  "terminalAt": "2026-12-11T00:00:01Z",
                  "result": {
                    "status": "PARTIAL",
                    "errorCode": "LLM_UNAVAILABLE",
                    "payload": {
                      "answer": {
                        "kind": "NO_EVIDENCE",
                        "text": "자료는 확인했지만 답변 작성 또는 검증을 완료할 수 없습니다.",
                        "sentences": [],
                        "citations": []
                      },
                      "missingFields": ["answer"]
                    },
                    "clarification": null
                  }
                }
                """);
    }

    @Test
    void preservesCancelledEnvelopeWithNullResultBytes() throws Exception {
        assertRelayed("4751402c-52a6-4a86-8065-cd6c4bd83994", """
                {
                  "jobId": "4751402c-52a6-4a86-8065-cd6c4bd83994",
                  "jobStatus": "CANCELLED",
                  "createdAt": "2026-12-11T00:00:00Z",
                  "terminalAt": "2026-12-11T00:00:01Z",
                  "result": null
                }
                """);
    }

    private void assertRelayed(String jobId, String json) throws Exception {
        // JSON을 다시 직렬화하면서 바뀌는 공백과 줄바꿈도 검출한다.
        byte[] expected = json.getBytes(UTF_8);
        try (var gateway = new PhaseTwoFixtures.Gateway()) {
            gateway.status = 200;
            gateway.body = expected;
            var keys = PhaseTwoFixtures.keys(directory, gateway.base(), BrowserCredential.HEADER, List.of("AI_READ", "AI_REVIEW"));
            try (var app = new PhaseTwoFixtures.App(keys)) {
                var response = app.send("GET", "/api/ai/v1/analyses/" + jobId, new byte[0],
                        "Authorization", "Bearer browser-credential");

                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.body()).isEqualTo(expected);
            }
        } finally {
            PhaseTwoFixtures.reset();
            PhaseTwoFixtures.assertNoThreads();
        }
    }
}
