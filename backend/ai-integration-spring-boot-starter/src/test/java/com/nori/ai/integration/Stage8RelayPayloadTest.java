package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.nori.ai.integration.config.AiIntegrationProperties.BrowserCredential;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

/** 현재 모델 payload의 실제 relay 바이트 보존을 확인한다. 인증·Gateway는 명시적 로컬 대역이다. */
@EnabledIfEnvironmentVariable(named = "AIGW_STAGE8_GATEWAY_RESULTS", matches = ".+")
class Stage8RelayPayloadTest {
    @TempDir Path directory;

    @Test void currentFinalAnswersAndPartialStatesKeepTheirExactBytes() throws Exception {
        var rows = PhaseTwoFixtures.JSON.readTree(Files.readString(Path.of(System.getenv("AIGW_STAGE8_GATEWAY_RESULTS"))));
        var checked = new ArrayList<String>();
        try (var gateway = new PhaseTwoFixtures.Gateway()) {
            var keys = PhaseTwoFixtures.keys(directory, gateway.base(), BrowserCredential.HEADER, List.of("AI_READ", "AI_REVIEW"));
            try (var app = new PhaseTwoFixtures.App(keys.properties())) {
                for (var row : rows) {
                    if (!row.has("terminal")) continue;
                    String id = row.path("id").asString();
                    var root = PhaseTwoFixtures.JSON.createObjectNode().put("jobId", id)
                            .put("jobStatus", row.path("terminal").path("jobStatus").asString()).put("resultAccess", "ALLOWED");
                    var result = root.putObject("result").put("status", row.path("terminal").path("resultStatus").asString());
                    result.set("payload", row.path("payload"));
                    result.set("clarification", row.path("payload").path("clarification"));
                    gateway.body = PhaseTwoFixtures.JSON.writeValueAsBytes(root);
                    gateway.status = 200;
                    gateway.contentType = "application/json";
                    var response = app.send("GET", "/api/ai/v1/analyses/" + id, new byte[0], "Authorization", "Bearer browser-credential");
                    assertThat(response.statusCode()).as(id).isEqualTo(200);
                    assertThat(response.body()).as(id).isEqualTo(gateway.body);
                    checked.add(id);
                }
            }
        } finally {
            PhaseTwoFixtures.reset();
            PhaseTwoFixtures.assertNoThreads();
        }
        assertThat(checked).hasSize(rows.size());
        String output = System.getenv("AIGW_STAGE8_WIDGET_OUT");
        if (output != null) {
            Files.createDirectories(Path.of(output));
            Files.writeString(Path.of(output, "relay-results.json"), PhaseTwoFixtures.JSON.writeValueAsString(Map.of(
                    "mode", "CURRENT_MODEL_PAYLOAD_LOCAL_REAL_RELAY", "checked", checked, "count", checked.size())) + "\n");
        }
    }
}
