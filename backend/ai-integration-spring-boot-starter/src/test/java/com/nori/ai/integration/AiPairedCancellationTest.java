package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import com.nori.ai.integration.api.*;
import com.nori.ai.integration.config.*;
import com.nori.ai.integration.security.AiDelegationCodec;
import com.nori.ai.integration.tool.*;
import com.nori.ai.integration.web.*;
import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

class AiPairedCancellationTest {
    static final Set<String> PERMISSIONS=Set.of("EQP_READ","MODEL_READ","AI_LOG_READ","AI_TRACE_READ");
    @TempDir Path directory;
    static final class State {
        final Map<String,java.util.concurrent.atomic.AtomicInteger> counts=new ConcurrentHashMap<>();
        final Set<String> calls=ConcurrentHashMap.newKeySet();
        final Map<String,Instant> deadlines=new ConcurrentHashMap<>();
        final Map<String,CountDownLatch> blocked=new ConcurrentHashMap<>();
        AiToolResult handle(AiToolCall call){calls.add(call.jobId());counts.computeIfAbsent(call.jobId(),ignored->new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();deadlines.put(call.jobId(),call.deadline());var release=blocked.get(call.jobId());if(release!=null)AiCallControlTest.ignoringInterrupt(release);return AiToolResultBoundaryTest.success();}
    }
    @Configuration(proxyBeanMethods=false) @EnableAutoConfiguration
    static class Host {
        @Bean org.springframework.beans.factory.SmartInitializingSingleton noDatabase(AiRuntimeResources resources){return resources::verifyDatabaseNotUsed;}
        @Bean AiRequestIdentityResolver resolver(){return request->{throw new IllegalStateException("내부 조회에서 현재 사용자 권한을 다시 읽으면 안 됩니다");};}
        @Bean AiToolRegistration registration(State state){return AiToolRegistration.of("example.read",state::handle);}
        @Bean @Order(Ordered.LOWEST_PRECEDENCE) SecurityFilterChain business(HttpSecurity http)throws Exception{return http.authorizeHttpRequests(auth->auth.anyRequest().denyAll()).build();}
    }
    static final class Pod implements AutoCloseable {
        final State state=new State();
        final ConfigurableApplicationContext context;
        final AiIntegrationProperties properties;
        final AiDelegationCodec codec;
        final AiToolDispatcher dispatcher;
        final AiCallControl control;
        final AiInternalResponseWriter responses;
        final AiRuntimeResources resources;
        Pod(AiIntegrationProperties p){
            properties=AiResourceBudgetTest.budget(p,100,20,1,3);
            var values=new LinkedHashMap<String,Object>(AiResourceBudgetTest.settings(properties));String prefix="nori.ai.integration.";
            values.put("server.address","127.0.0.1");values.put("server.port",0);values.put("logging.level.root","WARN");values.put("spring.main.banner-mode","off");
            values.put(prefix+"enabled",true);values.put(prefix+"system-id",p.systemId());values.put(prefix+"issuer",p.issuer());values.put(prefix+"gateway-base-url",p.gatewayBaseUrl());
            values.put(prefix+"service-token-file",p.serviceTokenFile().toString());values.put(prefix+"actor-private-jwk-file",p.actorPrivateJwkFile().toString());values.put(prefix+"gateway-token-file",p.gatewayTokenFile().toString());values.put(prefix+"delegation-key-file",p.delegationKeyFile().toString());
            int i=0;for(String permission:new TreeSet<>(PERMISSIONS))values.put(prefix+"permission-codes["+(i++)+"]",permission);
            values.put(prefix+"review-permission","EQP_READ");values.put(prefix+"tools[0].id","example.read");values.put(prefix+"tools[0].required-permissions[0]","EQP_READ");
            context=new SpringApplicationBuilder(Host.class).web(WebApplicationType.SERVLET).properties(values).initializers(app->app.getBeanFactory().registerSingleton("fixtureState",state)).run();
            codec=context.getBean(AiDelegationCodec.class);dispatcher=context.getBean(AiToolDispatcher.class);control=context.getBean(AiCallControl.class);responses=context.getBean(AiInternalResponseWriter.class);resources=context.getBean(AiRuntimeResources.class);
        }
        String base(){return "http://127.0.0.1:"+((WebServerApplicationContext)context).getWebServer().getPort();}
        @Override public void close(){state.blocked.values().forEach(CountDownLatch::countDown);await().atMost(Duration.ofSeconds(5)).until(resources::drained);context.close();}
    }
    /** 다른 저장소의 실제 G 클래스를 별도 classloader에서 쓰며 Spring 버전/전역 fixture를 섞지 않습니다. */
    static final class Gateway implements AutoCloseable {
        final URLClassLoader loader;final Object fixture;
        Gateway(Path directory)throws Exception{
            String raw=Files.readString(Path.of(System.getProperty("aigw.paired.classpathFile"))).lines().filter(line->line.startsWith("\"-Daigw.harness.classpath=")).findFirst().orElseThrow();
            String value=raw.substring("\"-Daigw.harness.classpath=".length(),raw.length()-1).replace("\\\\","\\");
            var urls=new ArrayList<URL>();for(String file:value.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)))urls.add(Path.of(file).toUri().toURL());
            loader=new URLClassLoader(urls.toArray(URL[]::new),ClassLoader.getPlatformClassLoader());
            // 두 Tomcat classloader가 JVM 전역 URL factory를 중복 등록하지 않게 시험 경계만 분리합니다.
            loader.loadClass("org.apache.catalina.webresources.TomcatURLStreamHandlerFactory").getMethod("disable").invoke(null);
            System.setProperty("aigw.pgBootstrapSha256",System.getProperty("aigw.paired.pgBootstrapSha256"));System.setProperty("aigw.flyway.sql.dir","flyway/sql");
            System.setProperty("aigw.rootDir",System.getProperty("aigw.paired.root"));System.setProperty("aigw.pgTestImage",System.getProperty("aigw.paired.pgImage"));
            fixture=loader.loadClass("com.nori.ai.gateway.app.job.ToolCallGateFixture").getConstructor().newInstance();Files.createDirectories(directory);try{call("open",new Class<?>[]{Path.class},directory);}catch(Exception|Error failure){try{call("close",new Class<?>[]{});loader.close();}catch(Exception cleanup){failure.addSuppressed(cleanup);}throw failure;}
        }
        Object call(String name,Class<?>[] types,Object... args)throws Exception{
            var thread=Thread.currentThread();var previous=thread.getContextClassLoader();thread.setContextClassLoader(loader);
            try{return fixture.getClass().getMethod(name,types).invoke(fixture,args);}
            catch(java.lang.reflect.InvocationTargetException failure){var cause=failure.getCause();if(cause instanceof Exception exception)throw exception;if(cause instanceof Error error)throw error;throw failure;}
            finally{thread.setContextClassLoader(previous);}
        }
        String base()throws Exception{return (String)call("baseUrl",new Class<?>[]{});}
        String create(String actor,Pod pod)throws Exception{return (String)call("create",new Class<?>[]{String.class,String.class},actor,pod.codec.issue(actor,PERMISSIONS));}
        String invoke(String job,String target,Path credential)throws Exception{return (String)call("invoke",new Class<?>[]{String.class,String.class,String.class,long.class},job,target,credential.toString(),10000L);}
        void cancel(String job)throws Exception{assertThat(call("cancel",new Class<?>[]{String.class},job)).isEqualTo(true);}
        @Override public void close(){try{call("close",new Class<?>[]{});loader.close();}catch(Exception failure){throw new IllegalStateException(failure);}}
    }
    static final class DelayedQuery implements AutoCloseable {
        final com.sun.net.httpserver.HttpServer server;
        final ExecutorService thread=Executors.newSingleThreadExecutor();
        final java.net.http.HttpClient client=java.net.http.HttpClient.newHttpClient();
        final CountDownLatch arrived=new CountDownLatch(1),release=new CountDownLatch(1);
        DelayedQuery(String target)throws Exception{
            server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(thread);
            server.createContext(AiInternalQueryController.PATH,exchange->{
                try{
                    byte[] body=exchange.getRequestBody().readNBytes(AiInternalQueryController.MAX_REQUEST_BYTES+1);arrived.countDown();
                    if(!release.await(5,TimeUnit.SECONDS))throw new java.io.IOException("fixture release timeout");
                    var request=java.net.http.HttpRequest.newBuilder(URI.create(target+AiInternalQueryController.PATH)).timeout(Duration.ofSeconds(5));
                    for(String name:List.of("Content-Type","Authorization","X-Request-Id","X-Actor-Subject","X-Delegation-Id","X-AI-Call-Id","X-AI-Call-Ticket"))request.header(name,exchange.getRequestHeaders().getFirst(name));
                    var result=client.send(request.POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(body)).build(),java.net.http.HttpResponse.BodyHandlers.ofByteArray());
                    exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(result.statusCode(),result.body().length);
                    try(var output=exchange.getResponseBody()){output.write(result.body());}
                }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                finally{exchange.close();}
            });server.start();
        }
        String base(){return "http://127.0.0.1:"+server.getAddress().getPort();}
        @Override public void close(){release.countDown();server.stop(0);thread.shutdownNow();client.shutdownNow();}
    }
    @Test void actualGatewayProducerAndDatabaseCancelWaitingQueryOnAnotherTcPodAndPreserveActualHandlerSlot()throws Exception{
        Assumptions.assumeTrue(System.getProperty("aigw.paired.classpathFile")!=null,"실제 G classpath/고정 PG 입력을 주입하는 별도 paired 선택 시험입니다");
        try(var gateway=new Gateway(directory.resolve("gateway"))){
            var original=PhaseTwoFixtures.keys(directory.resolve("tc"),gateway.base(),AiIntegrationProperties.BrowserCredential.HEADER,new ArrayList<>(new TreeSet<>(PERMISSIONS))).properties();
            Path credential=directory.resolve("gateway-token");Files.writeString(credential,UUID.randomUUID().toString());
            var p=new AiIntegrationProperties(true,original.browserCredential(),"TC","tc-fixture",gateway.base(),original.serviceTokenFile(),original.actorPrivateJwkFile(),credential,original.delegationKeyFile(),original.permissionCodes(),"EQP_READ",List.of(new AiIntegrationProperties.Tool("example.read",List.of("EQP_READ"))));
            try(var a=new Pod(p);var b=new Pod(p);var callers=Executors.newVirtualThreadPerTaskExecutor()){
                Instant issued=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).minusSeconds(175);
                var oldCodec=new AiDelegationCodec(p,Clock.fixed(issued,ZoneOffset.UTC));String actor="near-expiry";
                String expiring=(String)gateway.call("create",new Class<?>[]{String.class,String.class},actor,oldCodec.issue(actor,PERMISSIONS));
                assertThat(gateway.invoke(expiring,a.base(),credential)).isEqualTo("SUCCESS:null");
                Instant verifiedEnd=issued.plusSeconds(180);assertThat(a.state.deadlines.get(expiring)).isEqualTo(verifiedEnd);
                assertThat(Instant.parse((String)gateway.call("callDeadline",new Class<?>[]{String.class},expiring))).isAfter(verifiedEnd);
                assertThat(Instant.parse((String)gateway.call("startDeadline",new Class<?>[]{String.class},expiring))).isBeforeOrEqualTo(verifiedEnd);
                String running=gateway.create("running-actor",b);var release=new CountDownLatch(1);b.state.blocked.put(running,release);
                try{
                    var first=callers.submit(()->gateway.invoke(running,b.base(),credential));await().atMost(Duration.ofSeconds(5)).until(()->b.state.calls.contains(running));
                    String queued=gateway.create("waiting-actor",b);var waiting=callers.submit(()->gateway.invoke(queued,b.base(),credential));
                    await().until(()->b.dispatcher.queuedCount()==1);assertThat(b.control.responseReservations()).isOne();gateway.cancel(queued);
                    assertThat(waiting.get(5,TimeUnit.SECONDS)).isIn("TIMEOUT:TIMEOUT","SOURCE_UNAVAILABLE:SOURCE_UNAVAILABLE");assertThat(b.state.calls).doesNotContain(queued);await().until(()->b.dispatcher.queuedCount()==0&&b.responses.activeConnections()==1&&b.control.activeCalls()==1);
                    String normal=gateway.create("other-pod-actor",a);assertThat(gateway.invoke(normal,a.base(),credential)).isEqualTo("SUCCESS:null");assertThat(a.state.calls).contains(normal);
                    gateway.cancel(running);assertThat(first.get(5,TimeUnit.SECONDS)).isIn("TIMEOUT:TIMEOUT","SOURCE_UNAVAILABLE:SOURCE_UNAVAILABLE");
                    assertThat(b.dispatcher.activeCount()).isOne();assertThat(b.control.responseReservations()).isOne();assertThat(b.resources.drained()).isFalse();await().until(()->b.responses.activeConnections()==0);
                }finally{release.countDown();}
                await().until(b.resources::drained);
                String cancelled=gateway.create("cancel-before-arrival",b);gateway.cancel(cancelled);
                assertThat(gateway.invoke(cancelled,b.base(),credential)).isEqualTo("SOURCE_UNAVAILABLE:SOURCE_UNAVAILABLE");assertThat(b.state.calls).doesNotContain(cancelled);
                String delayed=gateway.create("late-first-arrival",b);
                try(var proxy=new DelayedQuery(b.base())){
                    var late=callers.submit(()->gateway.invoke(delayed,proxy.base(),credential));
                    assertThat(proxy.arrived.await(5,TimeUnit.SECONDS)).isTrue();gateway.cancel(delayed);proxy.release.countDown();
                    assertThat(late.get(5,TimeUnit.SECONDS)).isIn("TIMEOUT:TIMEOUT","SOURCE_UNAVAILABLE:SOURCE_UNAVAILABLE");
                    assertThat(b.state.calls).doesNotContain(delayed);await().until(()->b.dispatcher.queuedCount()==0&&b.control.activeCalls()==0&&b.responses.activeConnections()==0);
                }
                String lost=gateway.create("old-attempt",a);gateway.call("loseOwner",new Class<?>[]{String.class},lost);
                assertThat(gateway.invoke(lost,a.base(),credential)).isEqualTo("SOURCE_UNAVAILABLE:SOURCE_UNAVAILABLE");assertThat(a.state.calls).doesNotContain(lost);
                String same=gateway.create("two-tool-calls",a);var one=callers.submit(()->gateway.invoke(same,a.base(),credential));var two=callers.submit(()->gateway.invoke(same,a.base(),credential));
                assertThat(one.get(5,TimeUnit.SECONDS)).isEqualTo("SUCCESS:null");assertThat(two.get(5,TimeUnit.SECONDS)).isEqualTo("SUCCESS:null");assertThat(a.state.counts.get(same)).hasValue(2);
                await().until(()->a.resources.drained()&&b.resources.drained());System.out.println("P07_PAIRED actualGProducer=true actualGJobCancel=true actualPg=true tcPods=2 queuedHandler=0 actualFinallyHeld=true");
            }
        }
    }
}
