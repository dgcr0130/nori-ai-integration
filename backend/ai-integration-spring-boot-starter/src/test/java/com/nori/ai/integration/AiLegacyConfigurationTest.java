package com.nori.ai.integration;

import com.nori.ai.integration.config.*;
import static org.assertj.core.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class AiLegacyConfigurationTest {
    @Test void existingConsumerNeedsNoGatewayRevisionOrHikariBudgetAndRetainsBoundedV1(){
        var properties=new AiIntegrationProperties(true,AiIntegrationProperties.BrowserCredential.COOKIE,"TC","fixture","http://127.0.0.1",null,null,null,null,List.of(),"AI_REVIEW",List.of());
        var resources=new AiRuntimeResources(properties);
        assertThat(resources.ready()).isTrue();assertThat(properties.runtime()).isNull();assertThat(properties.database()).isNull();
        assertThat(properties.control().queryProtocolVersion()).isEqualTo(1);assertThat(properties.tool().maxConcurrent()).isEqualTo(8);assertThat(properties.tool().maxQueued()).isZero();
        assertThat(resources.applied()).containsEntry("databaseVerificationRequired",false).containsEntry("databaseVerified",false).doesNotContainKey("configRevision");
        resources.beginDrain();assertThat(resources.ready()).isFalse();assertThat(resources.drained()).isTrue();
    }
}
