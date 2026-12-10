package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.*;
import com.nori.ai.integration.api.*;
import com.nori.ai.integration.config.*;
import com.nori.ai.integration.security.*;
import com.nori.ai.integration.tool.*;
import com.nori.ai.integration.web.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.*;

class AiInternalAdmissionTest {
    @TempDir Path directory;
    @Test void injectedResourcesKeepAuthenticationFirstAndRestoreIdentityBeforeBusyOrNotReady()throws Exception{
        try(var f=new AiInternalQueryTest.Fixture(directory)){
            var p=AiResourceBudgetTest.budget(f.properties,20,20,1,0);
            for(String condition:List.of("not-ready","full","unsupported")){
                var resources=new AiRuntimeResources(p,f.registrations);if(!condition.equals("not-ready"))resources.verifyDatabaseNotUsed();
                var handlers=new AtomicInteger();
                try(var dispatcher=new AiToolDispatcher(f.clock,resources);var control=new AiCallControl(p,resources,f.clock);var responses=new AiInternalResponseWriter(resources,f.clock)){
                    var controller=new AiInternalQueryController(p,f.codec,dispatcher,new AiToolEnvelopeAssembler(),List.of(AiToolRegistration.of("example.read",AiInternalQueryTest.EXAMPLE_CONTRACT,call->{handlers.incrementAndGet();return AiToolResultBoundaryTest.success();})),f.clock,control,responses);
                    AiInternalResponseWriter.Reservation held=null;
                    if(condition.equals("full")){var occupied=new MockHttpServletRequest();occupied.setAsyncSupported(true);held=responses.reserve(occupied);}
                    try{
                        for(boolean authenticated:List.of(false,true)){
                            var body=f.body();body.put("version","2");var request=f.request(body);request.setAsyncSupported(!condition.equals("unsupported"));
                            request.addHeader("X-AI-Call-Id",UUID.randomUUID().toString());request.addHeader("X-AI-Call-Ticket","t".repeat(43));
                            if(!authenticated){request.removeHeader("Authorization");request.addHeader("Authorization","Bearer invalid");}
                            var response=new MockHttpServletResponse();controller.handle(request,response);
                            assertThat(response.getStatus()).isEqualTo(!authenticated?401:condition.equals("full")?429:503);
                            var result=PhaseTwoFixtures.JSON.readTree(response.getContentAsByteArray());
                            assertThat(result.path("jobId").asString()).isEqualTo(body.path("jobId").asString());
                            assertThat(result.path("toolId").asString()).isEqualTo("example.read");
                            assertThat(result.path("errorCode").asString()).isEqualTo(!authenticated?"SERVICE_AUTH_INVALID":condition.equals("full")?"SOURCE_BUSY":"SOURCE_UNAVAILABLE");
                            assertThat(response.getContentAsByteArray().length).isLessThan(1024);assertThat(control.activeCalls()).isZero();assertThat(handlers).hasValue(0);
                        }
                    }finally{if(held!=null)held.close();}
                }
            }
        }
    }
}
