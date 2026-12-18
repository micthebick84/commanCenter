package com.hamonsoft.netismaker.service.deploytool;

import com.hamonsoft.netismaker.service.applog.DockerLogsLauncher;
import com.hamonsoft.netismaker.util.ProcessTrees;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 끝나는 docker 명령 하나(`inspect`·`logs`, 따라가기 없음)를 시간 상한 안에서 돌린다 (스펙 2026-10-28 §4.3).
 * 빈이 아니다 — DeployToolService가 기존 {@link DockerLogsLauncher} 빈(자식 env에서 스택 비밀을 뺀다)으로 만들어 쓴다.
 * <ul>
 *   <li>stdout·stderr를 스레드 둘이 끝까지 비운다 — 한쪽 파이프가 차면 docker가 멈춰 다른 쪽도 끝나지 않는다.</li>
 *   <li>각 갈래는 마지막 {@code maxStreamBytes}(1MB)만 바이트로 둔다. 앞을 버렸으면 남은 첫 줄이 반쪽일 수 있어
 *       첫 `\n`까지 버린다(반쪽 UTF-8 글자도 같이 떨어진다) — 버린 바로 앞 바이트가 `\n`이면 첫 줄이 온전하므로 둔다.</li>
 *   <li>해석은 UTF-8, 줄은 `\n`으로만 나눈다(`\r`은 남긴다 — 줄 정리는 {@link DeployToolText}가 한다).</li>
 *   <li>시간 상한은 프로세스 종료와 두 읽기가 끝날 때까지 전체에 건다. 원격 데몬이면 docker가 띄운 ssh가 파이프를 쥐고 남을 수
 *       있어서다. 넘으면 프로세스 트리를 끝내고 스트림을 닫아 읽기 스레드를 거둔 뒤 {@code timedOut}(종료 코드 -1)을 돌려준다
 *       — 거두는 기다림도 {@link #READER_WAIT}로 묶여 부른 스레드는 늦어도 timeout + 4초에 돌아온다.</li>
 * </ul>
 * 출력 본문은 로그에 남기지 않는다.
 */
@Slf4j
public final class DockerCommand {

    /** 읽기 스레드 이름 앞머리 — 시험이 남은 스레드를 찾는다. */
    static final String THREAD_PREFIX = "deploy-tool-docker-";

    /** 시간 초과 뒤 트리 종료를 기다리는 시간. */
    static final Duration KILL_WAIT = Duration.ofSeconds(2);

    /** 트리를 끝내고 스트림을 닫은 뒤 읽기 스레드를 기다리는 시간. */
    static final Duration READER_WAIT = Duration.ofSeconds(2);

    private static final int READ_CHUNK = 8192;

    /** 끝난 명령의 결과. 시간 초과면 exitCode -1이고 두 출력은 그때까지 읽은 것이다. */
    public record Output(int exitCode, List<String> stdout, List<String> stderr, boolean truncated,
                         boolean timedOut) {
    }

    private final DockerLogsLauncher launcher;
    private final int maxStreamBytes;

    public DockerCommand(DockerLogsLauncher launcher) {
        this(launcher, DeployToolLimits.MAX_STREAM_BYTES);
    }

    /** 시험용 — 갈래 상한을 줄여 경계를 본다. */
    DockerCommand(DockerLogsLauncher launcher, int maxStreamBytes) {
        if (maxStreamBytes < 1) throw new IllegalArgumentException("maxStreamBytes는 1 이상이어야 합니다");
        this.launcher = launcher;
        this.maxStreamBytes = maxStreamBytes;
    }

    /**
     * command(실행 파일 경로부터 인자 전체 — 셸 없음)를 띄워 끝날 때까지(최대 timeout) 기다린다.
     *
     * @throws IOException 실행하지 못했거나(launcher 예외 그대로) 기다리는 중 인터럽트됐을 때({@link InterruptedIOException},
     *                     인터럽트 표시는 되살린다 — 프로세스 트리는 끝낸 뒤다)
     */
    public Output run(List<String> command, Duration timeout) throws IOException {
        long deadline = System.nanoTime() + timeout.toNanos();
        Process p = launcher.start(command);
        TailBuffer out = new TailBuffer(maxStreamBytes);
        TailBuffer err = new TailBuffer(maxStreamBytes);
        Thread outReader = reader(p.getInputStream(), out, "out");
        Thread errReader = reader(p.getErrorStream(), err, "err");
        outReader.start();
        errReader.start();
        boolean finished;
        try {
            finished = p.waitFor(remainingNanos(deadline), TimeUnit.NANOSECONDS)
                    && join(outReader, remainingNanos(deadline))
                    && join(errReader, remainingNanos(deadline));
        } catch (InterruptedException e) {
            stop(p, outReader, errReader);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("docker 명령을 기다리는 중 인터럽트됨");
        }
        if (!finished) {
            stop(p, outReader, errReader);
            log.info("docker {} 시간 초과({}ms) — 프로세스 트리를 끝냄", command.size() > 1 ? command.get(1) : "",
                    timeout.toMillis());
            return output(-1, out, err, true);
        }
        return output(p.exitValue(), out, err, false);
    }

    private static Output output(int exitCode, TailBuffer out, TailBuffer err, boolean timedOut) {
        TailBuffer.Lines o = out.lines();
        TailBuffer.Lines e = err.lines();
        return new Output(exitCode, o.lines(), e.lines(), o.truncated() || e.truncated(), timedOut);
    }

    /**
     * 트리를 끝내고 두 스트림을 닫아 읽기 스레드를 거둔다. 인터럽트 상태여도 끝까지 한다. 부른 스레드가 기다리는 시간은
     * {@link #KILL_WAIT} + {@link #READER_WAIT}로 묶인다.
     * 닫기는 따로 띄운 스레드에서 한다 — Windows에서는 같은 파이프 핸들에 걸린 read가 돌아올 때까지 {@code close()}도
     * 막힌다(2026-12-18 실측: 자식이 끝날 때까지 6.6초). 그래서 파이프를 쥔 프로세스가 트리 종료 뒤에도 남으면 닫기·읽기 스레드는
     * 그 프로세스가 끝날 때까지 남고(데몬 스레드), 이 메서드는 경고만 남기고 돌아온다.
     */
    private static void stop(Process p, Thread outReader, Thread errReader) {
        boolean interrupted = Thread.interrupted();
        ProcessTrees.killTree(p, KILL_WAIT);
        Thread closer = new Thread(() -> {
            closeQuietly(p.getInputStream());
            closeQuietly(p.getErrorStream());
        }, THREAD_PREFIX + "close");
        closer.setDaemon(true);
        closer.start();
        long deadline = System.nanoTime() + READER_WAIT.toNanos();
        try {
            boolean ended = join(outReader, remainingNanos(deadline))
                    & join(errReader, remainingNanos(deadline))
                    & join(closer, remainingNanos(deadline));
            if (!ended) {
                log.warn("docker 읽기 스레드가 {}초 안에 끝나지 않음(파이프를 쥔 자식 프로세스가 남음)", READER_WAIT.toSeconds());
            }
        } catch (InterruptedException e) {
            interrupted = true;
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static boolean join(Thread t, long nanos) throws InterruptedException {
        if (nanos > 0) TimeUnit.NANOSECONDS.timedJoin(t, nanos);
        return !t.isAlive();
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException | RuntimeException ignored) {
            // 이미 닫힘
        }
    }

    private static long remainingNanos(long deadline) {
        return Math.max(0L, deadline - System.nanoTime());
    }

    private static Thread reader(InputStream in, TailBuffer buf, String role) {
        Thread t = new Thread(() -> drain(in, buf), THREAD_PREFIX + role);
        t.setDaemon(true);
        return t;
    }

    /** EOF(또는 스트림을 닫아 생긴 IOException)까지 읽는다. */
    private static void drain(InputStream in, TailBuffer buf) {
        byte[] chunk = new byte[READ_CHUNK];
        try (in) {
            int n;
            while ((n = in.read(chunk)) != -1) {
                buf.append(chunk, n);
            }
        } catch (IOException e) {
            // 프로세스를 끝내거나 스트림을 닫으면 여기로 온다 — EOF와 같다
        } catch (RuntimeException e) {
            log.warn("docker 출력 읽기 실패: {}", e.getClass().getSimpleName());
        }
    }

    /** 끝 maxBytes만 남기는 바이트 버퍼. 읽기 스레드와 결과를 만드는 스레드가 함께 쓰므로 메서드를 잠근다. */
    static final class TailBuffer {

        record Lines(List<String> lines, boolean truncated) {
        }

        private final int maxBytes;
        private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
        /** 첫 조각에서 이미 버린 바이트 수. */
        private int firstOffset;
        /** 들고 있는 바이트 수(firstOffset 뺀 것). */
        private int size;
        private boolean dropped;
        private byte lastDropped;

        TailBuffer(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        synchronized void append(byte[] data, int len) {
            if (len <= 0) return;
            chunks.addLast(Arrays.copyOf(data, len));
            size += len;
            while (size > maxBytes) {
                byte[] first = chunks.peekFirst();
                int avail = first.length - firstOffset;
                int excess = size - maxBytes;
                if (avail <= excess) {
                    lastDropped = first[first.length - 1];
                    chunks.removeFirst();
                    firstOffset = 0;
                    size -= avail;
                } else {
                    firstOffset += excess;
                    lastDropped = first[firstOffset - 1];
                    size -= excess;
                }
                dropped = true;
            }
        }

        /** UTF-8로 풀어 `\n`으로 나눈 줄. 끝의 `\n` 뒤 빈 조각은 줄이 아니다. 앞을 버렸으면 반쪽 첫 줄을 뺀다. */
        synchronized Lines lines() {
            byte[] all = new byte[size];
            int pos = 0;
            boolean first = true;
            for (byte[] c : chunks) {
                int from = first ? firstOffset : 0;
                System.arraycopy(c, from, all, pos, c.length - from);
                pos += c.length - from;
                first = false;
            }
            int start = 0;
            if (dropped && lastDropped != '\n') {
                int nl = indexOf(all, (byte) '\n');
                start = nl < 0 ? all.length : nl + 1;
            }
            String text = new String(all, start, all.length - start, StandardCharsets.UTF_8);
            List<String> lines = new ArrayList<>();
            int from = 0;
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\n') {
                    lines.add(text.substring(from, i));
                    from = i + 1;
                }
            }
            if (from < text.length()) lines.add(text.substring(from));
            return new Lines(List.copyOf(lines), dropped);
        }

        private static int indexOf(byte[] a, byte b) {
            for (int i = 0; i < a.length; i++) {
                if (a[i] == b) return i;
            }
            return -1;
        }
    }
}
