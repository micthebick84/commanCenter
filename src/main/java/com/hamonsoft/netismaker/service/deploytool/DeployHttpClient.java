package com.hamonsoft.netismaker.service.deploytool;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 배포된 앱에 보내는 HTTP GET·HEAD 한 번 (스펙 2026-10-28 §4.3 `http_get`). 빈이 아니다 — DeployToolService가 만들어 쓰고,
 * 시험은 하위 클래스로 바꿔 끼울 수 있다. 대상 URI(데몬이 알려 준 게시 포트)를 정하는 것은 호출자 몫이다.
 * <ul>
 *   <li>리다이렉트를 따라가지 않는다(3xx는 Location 헤더만 보인다). 프록시를 쓰지 않고 HTTP/1.1로만 보낸다
 *       (h2c 업그레이드 헤더를 앱에 보내지 않게).</li>
 *   <li>요청 헤더는 고정 — `User-Agent: symphony-question/1`, `Accept: *&#47;*`(JDK가 붙이는 Host 등은 그대로).</li>
 *   <li>연결·헤더·본문 전체를 timeout 하나로 묶는다 — {@code HttpRequest.timeout}은 응답 헤더까지만 재므로 {@code sendAsync}의
 *       future를 남은 시간만큼 기다리고, 넘으면 future를 취소하고 {@link HttpTimeoutException}을 던진다.</li>
 *   <li>본문은 {@link DeployToolLimits#MAX_BODY_BYTES}(256KB)까지만 받고 구독을 끊는다({@code truncated}). HEAD는 본문을 읽지 않는다.</li>
 * </ul>
 * 클라이언트는 호출마다 만든다 — 연결 제한 시간을 요청 제한 시간보다 길게 둘 수 없어서다. 끝나면 {@code shutdownNow}로 바로
 * 닫는다({@code close}는 진행 중 교환을 기다려 본문이 멈춘 서버에서 멈춘다).
 */
public class DeployHttpClient {

    static final String USER_AGENT = "symphony-question/1";
    static final String ACCEPT = "*/*";

    /**
     * 앱의 응답.
     *
     * @param headerLines `이름: 값` 줄(상태 줄 제외, 값이 여럿이면 줄도 여럿). JDK HTTP 클라이언트는 응답에 온 순서를 보존하지 않아
     *                    이름순(대소문자 무시)이고 이름은 JDK가 정한 표기(HTTP/1.1은 소문자)다
     * @param contentType `Content-Type` 헤더, 없으면 null
     * @param body        받은 본문(HEAD면 빈 배열)
     * @param truncated   본문이 상한을 넘어 앞만 받았는지
     */
    public record Reply(int status, List<String> headerLines, String contentType, byte[] body, boolean truncated) {
    }

    private final int maxBodyBytes;

    public DeployHttpClient() {
        this(DeployToolLimits.MAX_BODY_BYTES);
    }

    DeployHttpClient(int maxBodyBytes) {
        this.maxBodyBytes = maxBodyBytes;
    }

    /**
     * method(`GET`·`HEAD`)로 uri에 요청한다.
     *
     * @throws HttpTimeoutException timeout 안에 연결·응답·본문이 끝나지 않았을 때
     * @throws IOException          연결 거부 등 전송 실패
     * @throws IllegalArgumentException method가 GET·HEAD가 아니거나 uri·timeout이 틀렸을 때
     */
    public Reply send(String method, URI uri, Duration timeout) throws IOException, InterruptedException {
        boolean head = DeployToolArgs.HEAD.equals(method);
        if (!head && !DeployToolArgs.GET.equals(method)) {
            throw new IllegalArgumentException("GET·HEAD만 보낼 수 있습니다: " + method);
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .setHeader("User-Agent", USER_AGENT)
                .setHeader("Accept", ACCEPT);
        HttpRequest request = head ? b.HEAD().build() : b.GET().build();
        HttpResponse.BodyHandler<Body> handler = head
                ? info -> HttpResponse.BodySubscribers.replacing(new Body(new byte[0], false))
                : info -> new CappedBodySubscriber(maxBodyBytes);
        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(timeout)
                .build();
        try {
            CompletableFuture<HttpResponse<Body>> future = http.sendAsync(request, handler);
            HttpResponse<Body> res;
            try {
                res = future.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                throw new HttpTimeoutException(timeout.toMillis() + "ms 안에 응답이 끝나지 않았습니다");
            } catch (InterruptedException e) {
                future.cancel(true);
                throw e;
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException io) throw io;
                if (cause instanceof RuntimeException re) throw re;
                throw new IOException(cause);
            }
            List<String> headerLines = new ArrayList<>();
            res.headers().map().forEach((name, values) -> values.forEach(v -> headerLines.add(name + ": " + v)));
            String contentType = res.headers().firstValue("Content-Type").orElse(null);
            Body body = res.body();
            return new Reply(res.statusCode(), List.copyOf(headerLines), contentType, body.bytes(), body.truncated());
        } finally {
            http.shutdownNow();
        }
    }

    /** 받은 본문과 잘렸는지. */
    record Body(byte[] bytes, boolean truncated) {
    }

    /**
     * max바이트까지만 모으는 본문 구독자. 넘치는 바이트가 오면 결과를 먼저 완료하고(취소한 뒤에는 onComplete가 오지 않는다)
     * 구독을 끊는다. 정확히 max바이트에서 끝난 본문은 onComplete로 잘리지 않은 것으로 끝난다.
     */
    static final class CappedBodySubscriber implements HttpResponse.BodySubscriber<Body> {

        private final int max;
        private final CompletableFuture<Body> result = new CompletableFuture<>();
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        private boolean done;

        CappedBodySubscriber(int max) {
            this.max = max;
        }

        @Override
        public CompletionStage<Body> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            if (subscription != null) {
                s.cancel();
                return;
            }
            subscription = s;
            s.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (done) return;
            for (ByteBuffer bb : items) {
                int room = max - buf.size();
                int n = bb.remaining();
                if (n > room) {
                    byte[] part = new byte[room];
                    bb.get(part);
                    buf.write(part, 0, room);
                    done = true;
                    result.complete(new Body(buf.toByteArray(), true));
                    subscription.cancel();
                    return;
                }
                byte[] all = new byte[n];
                bb.get(all);
                buf.write(all, 0, n);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable t) {
            if (done) return;
            done = true;
            result.completeExceptionally(t);
        }

        @Override
        public void onComplete() {
            if (done) return;
            done = true;
            result.complete(new Body(buf.toByteArray(), false));
        }
    }
}
