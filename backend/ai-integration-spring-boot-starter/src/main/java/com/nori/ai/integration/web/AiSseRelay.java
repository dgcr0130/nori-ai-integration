package com.nori.ai.integration.web;

import com.nori.ai.integration.api.AiRequestIdentity;
import com.nori.ai.integration.observability.AiRequestLog;
import com.nori.ai.integration.security.AiIdentityService;
import com.nori.ai.integration.security.AiIdentityService.Failure;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;

public final class AiSseRelay implements AutoCloseable {
    private static final int CHECK_SECONDS = 15;
    private final AiGatewayRelay gateway;
    private final java.util.concurrent.Semaphore slots;
    private final AiIdentityService identities;
    private final ScheduledThreadPoolExecutor timers;
    private final ThreadPoolExecutor readers;
    private final java.util.concurrent.ExecutorService guards=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Stream> active = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();

    public AiSseRelay(AiGatewayRelay gateway, AiIdentityService identities) {
        this(gateway, identities, new ScheduledThreadPoolExecutor(2,
                Thread.ofPlatform().daemon().name("nori-ai-sse-timer-", 0).factory()));
    }

    public AiSseRelay(AiGatewayRelay gateway, AiIdentityService identities, ScheduledThreadPoolExecutor timers) {
        this.gateway = gateway;
        this.identities = identities;
        this.timers = timers;
        this.timers.setRemoveOnCancelPolicy(true);
        int maximum=gateway.resources().properties().sse().maxConnections();
        slots=new java.util.concurrent.Semaphore(maximum);
        gateway.resources().registerDrain(()->active.isEmpty(),()->{closed.set(true);active.forEach(Stream::close);});
        readers = new ThreadPoolExecutor(0, maximum, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
                Thread.ofVirtual().name("nori-ai-sse-reader-", 0).factory());
    }

    public void start(HttpServletRequest request, HttpServletResponse response, HttpUriRequestBase upstream,
            AiRequestIdentity identity, AiRequestLog log) throws IOException {
        final Stream stream;
        synchronized(gateway.resources()){
            if(closed.get() || !gateway.resources().ready() || !slots.tryAcquire())throw new Failure(503,"GATEWAY_UNAVAILABLE","connect");
            try{stream=new Stream(request,response,upstream,identity,log);}
            catch(RuntimeException failure){slots.release();throw failure;}
            active.add(stream);
        }
        stream.async.addListener(stream);
        stream.async.setTimeout(gateway.resources().properties().sse().lifetime().toMillis());
        try {
            synchronized(stream){
                stream.heartbeat = timers.scheduleAtFixedRate(stream::tick, CHECK_SECONDS, CHECK_SECONDS, TimeUnit.SECONDS);
                stream.deadline = timers.schedule(stream::close, gateway.resources().properties().sse().lifetime().toMillis(), TimeUnit.MILLISECONDS);
                if(stream.ended.get()){stream.heartbeat.cancel(false);stream.deadline.cancel(false);}
            }
            readers.execute(stream::read);
        } catch (RejectedExecutionException exhausted) {
            log.error(response, new Failure(503, "GATEWAY_UNAVAILABLE", "connect"));
            stream.close();
            stream.taskFinished();
        }
    }

    public int activeConnections() { return active.size(); }
    public int pendingTimers() { return timers.getQueue().size(); }
    public int activeReaders(){return readers.getActiveCount();}
    public long activeGuards(){return active.stream().filter(stream->stream.guardHeld.get()).count();}
    public long pendingBytes(){return active.stream().mapToLong(Stream::pendingBytes).sum();}

    private final class Stream implements AsyncListener, WriteListener {
        private final HttpServletRequest request;
        private final AiRequestSnapshot.Captured captured;
        private final AtomicBoolean guardRunning=new AtomicBoolean();
        private final AtomicBoolean guardHeld=new AtomicBoolean();
        private final HttpServletResponse response;
        private final HttpUriRequestBase upstream;
        private final AiRequestIdentity initial;
        private final AiRequestLog log;
        private final AsyncContext async;
        private final ArrayDeque<byte[]> output = new ArrayDeque<>();
        private final AtomicBoolean ended = new AtomicBoolean();
        private final TerminalParser parser = new TerminalParser();
        private ServletOutputStream downstream;
        private volatile ScheduledFuture<?> heartbeat;
        private volatile ScheduledFuture<?> deadline;
        private int queued;
        private boolean draining;
        private boolean written;
        private boolean headersFlushed;
        private boolean heartbeatPending;
        private final AtomicBoolean taskEnded=new AtomicBoolean();
        private final AtomicBoolean returned=new AtomicBoolean();
        private boolean completing;
        private boolean containerError;

        Stream(HttpServletRequest request, HttpServletResponse response, HttpUriRequestBase upstream,
                AiRequestIdentity initial, AiRequestLog log) {
            captured=AiRequestSnapshot.capture(request);
            this.request=captured.request();
            this.response = response;
            this.upstream = upstream;
            this.initial = initial;
            this.log = log;
            async = request.startAsync(request, response);
        }

        void read() {
            try (var opened = gateway.openSse(upstream)) {
                try {
                synchronized (this) {
                    if (ended.get()) return;
                    gateway.copyHeaders(opened, response, log);
                    if (opened.getCode() >= 200 && opened.getCode() < 300) {
                        response.setHeader("X-Accel-Buffering", "no");
                        response.setHeader("Cache-Control", "no-cache");
                    }
                    downstream = response.getOutputStream();
                    downstream.setWriteListener(this);
                }
                if (opened.getCode() < 200 || opened.getCode() >= 300) {
                    var captured=new java.io.ByteArrayOutputStream();
                    int budget=gateway.resources().properties().sse().bufferBytesPerConnection();
                    if(opened.getEntity()!=null){var input=opened.getEntity().getContent();byte[] bytes=new byte[Math.max(1,Math.min(4096,budget/2))];int count;
                        while(!ended.get()&&(count=input.read(bytes))!=-1){if(captured.size()+count<=budget/2)captured.write(bytes,0,count);enqueue(bytes,count);}}
                    gateway.record(opened.getCode(),captured.toByteArray(),log);
                    finish();
                    return;
                }
                log.record("connect", opened.getCode(), null, null, null);
                if (opened.getEntity() != null) {
                    var input = opened.getEntity().getContent();
                    byte[] buffer = new byte[Math.min(4096,gateway.resources().properties().sse().bufferBytesPerConnection())];
                    int count;
                    while (!ended.get() && (count = input.read(buffer)) != -1) {
                        synchronized(this){
                            int end=parser.accept(buffer,count);enqueue(buffer,end);
                            flushHeartbeat();
                            if(parser.terminal)break;
                        }
                    }
                }
                finish();
                } catch(IOException | RuntimeException failure){
                    // close()가 무한 SSE 본문을 먼저 소비하지 않도록 오류 경계에서 교환을 먼저 취소합니다.
                    upstream.cancel();throw failure;
                }
            } catch (SocketTimeoutException timeout) {
                fail(new Failure(504, "GATEWAY_TIMEOUT", "connect"));
            } catch (IOException failure) {
                if (!ended.get()) fail(new Failure(503, "GATEWAY_UNAVAILABLE", "connect"));
            } catch (RuntimeException failure) {
                if (!ended.get()) fail(new Failure(503, "GATEWAY_UNAVAILABLE", "relay"));
            } finally { taskFinished(); }
        }

        void taskFinished(){taskEnded.set(true);returnIfFinished();}
        void returnIfFinished(){if(taskEnded.get()&&ended.get()&&!guardHeld.get()&&returned.compareAndSet(false,true)){active.remove(this);slots.release();}}

        synchronized void tick() {
            if(ended.get() || !guardHeld.compareAndSet(false,true))return;
            guardRunning.set(true);
            try {guards.execute(()->{
                try {
                AiRequestIdentity current=null;Failure denied=null;
                try {current=identities.current(request);}catch(Failure failure){denied=failure;}
                synchronized(this){
                    guardRunning.set(false);
                    if(!ended.get()) {
                        if(denied!=null || !initial.equals(current)) {log.record("identity",response.getStatus(),denied==null?null:denied.code(),null,null);close();}
                        else try {if(downstream!=null&&!draining)heartbeatPending=true;flushHeartbeat();drain();}
                        catch(IOException disconnected){close();}
                    }
                }
                } finally {guardRunning.set(false);guardHeld.set(false);returnIfFinished();}
            });}catch(RejectedExecutionException rejected){guardRunning.set(false);guardHeld.set(false);close();returnIfFinished();}
        }

        private void flushHeartbeat()throws IOException{
            if(heartbeatPending && parser.boundary && !parser.terminal && !ended.get() && !guardRunning.get()){
                heartbeatPending=false;enqueue(": keepalive\n\n".getBytes(StandardCharsets.US_ASCII));
            }
        }
        void enqueue(byte[] bytes)throws IOException{enqueue(bytes,bytes.length);}
        synchronized void enqueue(byte[] bytes,int length) throws IOException {
            if(ended.get() || length==0)return;
            int maximum=gateway.resources().properties().sse().bufferBytesPerConnection();
            // heartbeat도 작은 유효 예산에 맞게 나누며 빠른 소비자를 프레임 크기만으로 거절하지 않습니다.
            for(int offset=0;offset<length&&!ended.get();){
                int count=Math.min(maximum,length-offset);
                if((long)queued+count>maximum){log.record("relay",response.getStatus(),"GATEWAY_UNAVAILABLE",null,null);close();return;}
                output.add(Arrays.copyOfRange(bytes,offset,offset+count));queued+=count;offset+=count;drain();
            }
        }

        private void drain() throws IOException {
            if(ended.get() || guardRunning.get() || downstream==null)return;
            if(!headersFlushed){if(!downstream.isReady())return;downstream.flush();headersFlushed=true;}
            while (!ended.get() && !guardRunning.get() && downstream != null && downstream.isReady() && !output.isEmpty()) {
                byte[] bytes = output.peek();
                if(!written){downstream.write(bytes);written=true;}
                if(!downstream.isReady())return;
                downstream.flush();
                output.remove();queued-=bytes.length;written=false;
            }
            if (draining && output.isEmpty()) close();
        }

        synchronized int pendingBytes(){return queued;}
        synchronized void finish() throws IOException { draining = true; drain(); }
        @Override public synchronized void onWritePossible() throws IOException { drain(); }
        @Override public void onError(Throwable failure) { close(); }

        synchronized void fail(Failure failure) {
            if (ended.get()) return;
            try { log.error(response, failure); }
            catch (IOException disconnected) { log.record("relay", response.getStatus(), failure.code(), null, null); }
            finally { close(); }
        }

        void close() {
            try { release(); } finally { if(ended.get())complete(); }
        }

        /**
         * Tomcat은 AsyncListener.onError가 반환된 뒤 응용 스레드의 AsyncContext 사용을 IllegalStateException으로 거부한다.
         * 이 리스너는 startAsync 직후 첫 번째로 등록되어 onError가 가장 먼저 호출되므로, 같은 잠금으로 onError 진입 전에만 여기서 끝내고
         * 그 뒤의 종료는 onError(컨테이너 스레드)가 맡는다.
         */
        private void complete() {
            captured.end().run();
            synchronized(this){
                if(completing || containerError)return;
                completing=true;async.complete();
            }
        }

        boolean release() {
            int status;
            synchronized (this) {
                // 종료와 쓰기를 같은 잠금으로 직렬화하여 종료 뒤 새 쓰기를 막는다.
                if (!ended.compareAndSet(false, true)) return false;
                output.clear();
                queued = 0;
                // 잠금을 놓으면 컨테이너가 complete 후 응답을 재사용할 수 있으므로 기록할 상태 코드는 여기서 읽는다.
                status = response.getStatus();
            }
            try {
                var tick = heartbeat;
                var expiry = deadline;
                if (tick != null) tick.cancel(false);
                if (expiry != null) expiry.cancel(false);
                // 상류 응답 본문은 스레드 안전하지 않으므로 읽기 스레드만 닫는다(read의 try-with-resources).
                // 다른 스레드는 교환을 취소해 진행 중인 읽기를 끝내기만 한다.
                upstream.cancel();
            } finally {
                // ended가 true가 되면 다시 정리할 기회가 없으므로 정리 단계가 실패해도 연결 자리는 반드시 반납한다.
                captured.end().run();
                // 처리기와 출력 연결이 모두 끝나야 점유를 한 번 반환합니다.
                returnIfFinished();
            }
            log.record("relay", status, null, null, null);
            return true;
        }
        @Override public void onComplete(AsyncEvent event) { release(); }
        @Override public void onTimeout(AsyncEvent event) { close(); }
        @Override public void onError(AsyncEvent event) {
            synchronized (this) { containerError = true; }
            release();
            captured.end().run();
            synchronized (this) {
                // 브라우저 쓰기 실패처럼 응용 스레드가 먼저 종료를 시작했어도 아직 complete하지 않았으면 컨테이너 스레드가 끝낸다.
                if (completing) return;
                completing = true;
            }
            async.complete();
        }
        @Override public void onStartAsync(AsyncEvent event) { event.getAsyncContext().addListener(this); }
    }

    private static final class TerminalParser {
        private final StringBuilder line = new StringBuilder();
        private String event = "";
        private boolean longLine;
        private boolean terminal;
        private boolean boundary=true;
        int accept(byte[] bytes, int length) {
            for (int index = 0; index < length; index++) {
                int value = bytes[index] & 0xff;
                if(value=='\r'){boundary=false;continue;}
                if (value == '\n') {
                    if (line.isEmpty() && !longLine) {
                        boundary=true;
                        terminal = Set.of("job.completed", "job.partial", "job.failed", "job.cancelled").contains(event);
                        event = "";
                        if (terminal) return index + 1;
                    } else {boundary=false;if(!longLine && line.toString().startsWith("event:"))event=line.substring(6).strip();}
                    line.setLength(0);
                    longLine = false;
                } else {boundary=false;if(line.length()<128)line.append((char)value);else longLine=true;}
            }
            return length;
        }
    }

    @Override public void close() {
        closed.set(true);
        gateway.resources().beginDrain();
        active.forEach(Stream::close);
        timers.shutdownNow();
        readers.shutdownNow();
        guards.shutdownNow();
        try {
            if (!timers.awaitTermination(5, TimeUnit.SECONDS) || !readers.awaitTermination(5, TimeUnit.SECONDS) || !guards.awaitTermination(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("AI 스트림 실행 자원이 종료되지 않았습니다.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("AI 스트림 실행 자원 종료가 중단되었습니다.");
        }
    }
}
