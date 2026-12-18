package com.hamonsoft.netismaker.service.deploytool;

import com.hamonsoft.netismaker.service.applog.FakeDockerProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 유한 docker 실행 — 실제 docker는 띄우지 않는다(가짜 프로세스). */
@Timeout(10)
class DockerCommandTest {

    private static final List<String> CMD = List.of("docker", "inspect", "--type", "container", "netis-task-12");

    private final List<List<String>> started = new CopyOnWriteArrayList<>();

    @Test
    void 종료_코드와_두_출력을_따로_돌려준다() throws IOException {
        FakeDockerProcess p = new FakeDockerProcess();
        p.writeOut("첫 줄 한글\r\n둘\n");
        p.writeErr("Error: No such container: netis-task-12\n");
        p.exit(3);
        DockerCommand cmd = new DockerCommand(c -> {
            started.add(c);
            return p;
        });

        DockerCommand.Output out = cmd.run(CMD, Duration.ofSeconds(5));

        assertThat(started).containsExactly(CMD);
        assertThat(out.exitCode()).isEqualTo(3);
        assertThat(out.stdout()).containsExactly("첫 줄 한글\r", "둘");
        assertThat(out.stderr()).containsExactly("Error: No such container: netis-task-12");
        assertThat(out.truncated()).isFalse();
        assertThat(out.timedOut()).isFalse();
    }

    @Test
    void 끝에_줄바꿈이_없는_마지막_줄도_돌려준다() throws IOException {
        FakeDockerProcess p = new FakeDockerProcess();
        p.writeOut("state={} restarts=0");
        p.exit(0);

        DockerCommand.Output out = new DockerCommand(c -> p).run(CMD, Duration.ofSeconds(5));

        assertThat(out.stdout()).containsExactly("state={} restarts=0");
        assertThat(out.stderr()).isEmpty();
        assertThat(out.exitCode()).isZero();
    }

    @Test
    void stderr를_따로_비워_docker가_멈추지_않는다() throws Exception {
        // 가짜 stderr는 64KB에서 막힌다 — stdout만 끝까지 읽고 stderr를 나중에 읽으면 exit에 닿지 못해 시간 초과가 된다.
        FakeDockerProcess p = new FakeDockerProcess();
        Thread writer = new Thread(() -> {
            p.writeErr(("e".repeat(99) + "\n").repeat(2000)); // 200KB
            p.writeOut("done\n");
            p.exit(0);
        });
        DockerCommand cmd = new DockerCommand(c -> {
            writer.start();
            return p;
        });

        DockerCommand.Output out = cmd.run(CMD, Duration.ofSeconds(5));

        assertThat(out.timedOut()).isFalse();
        assertThat(out.exitCode()).isZero();
        assertThat(out.stdout()).containsExactly("done");
        assertThat(out.stderr()).hasSize(2000);
        writer.join(2000);
    }

    @Test
    void 시간이_넘으면_프로세스_트리를_끝내고_timedOut() throws IOException {
        FakeDockerProcess p = new FakeDockerProcess();
        p.writeOut("partial\n");
        DockerCommand cmd = new DockerCommand(c -> p);

        long t0 = System.nanoTime();
        DockerCommand.Output out = cmd.run(CMD, Duration.ofMillis(200));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

        assertThat(elapsedMs).isLessThan(2000);
        assertThat(out.timedOut()).isTrue();
        assertThat(out.exitCode()).isEqualTo(-1);
        assertThat(p.isAlive()).isFalse();
        assertThat(p.destroyForciblyCount()).isPositive();
        assertThat(readerThreadsAlive()).as("읽기 스레드가 남지 않는다").isEmpty();
    }

    @Test
    void 파이프를_쥔_프로세스가_남아도_정해진_시간_안에_돌아온다() throws Exception {
        // Windows에서는 걸린 read가 돌아오기 전까지 close()도 막힌다 — 트리 종료 뒤에도 파이프를 쥔 프로세스가 남은 경우를 흉내 낸다.
        StuckPipeProcess p = new StuckPipeProcess();
        try {
            long t0 = System.nanoTime();
            DockerCommand.Output out = new DockerCommand(c -> p).run(CMD, Duration.ofMillis(200));
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

            assertThat(out.timedOut()).isTrue();
            assertThat(out.exitCode()).isEqualTo(-1);
            long bound = 200 + DockerCommand.KILL_WAIT.toMillis() + DockerCommand.READER_WAIT.toMillis();
            assertThat(elapsedMs).isLessThan(bound + 1000);
        } finally {
            p.release.countDown();
            awaitNoReaderThreads();
        }
    }

    @Test
    void 출력이_1MB를_넘으면_끝쪽만_남기고_반쪽_첫_줄은_버린다() throws IOException {
        // 한 줄 100바이트 × 15000줄 = 1.5MB. 1MB(1048576)는 100의 배수가 아니라 경계가 줄 가운데에 걸린다.
        FakeDockerProcess p = new FakeDockerProcess();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 15000; i++) sb.append(line(i));
        p.writeOut(sb.toString());
        p.writeErr("small\n");
        p.exit(0);

        DockerCommand.Output out = new DockerCommand(c -> p).run(CMD, Duration.ofSeconds(5));

        int kept = 1048576 / 100; // 온전한 줄만
        assertThat(out.truncated()).isTrue();
        assertThat(out.stdout()).hasSize(kept);
        assertThat(out.stdout().get(0)).isEqualTo(line(15000 - kept).stripTrailing());
        assertThat(out.stdout().get(kept - 1)).isEqualTo(line(14999).stripTrailing());
        assertThat(out.stderr()).containsExactly("small");
    }

    @Test
    void 버린_경계가_줄_끝이면_첫_줄을_그대로_둔다() throws IOException {
        FakeDockerProcess p = new FakeDockerProcess();
        p.writeOut("aaaa\nbbbb\ncccc\n"); // 15바이트 중 끝 10바이트 = "bbbb\ncccc\n" — 바로 앞 바이트가 \n
        p.exit(0);
        assertThat(new DockerCommand(c -> p, 10).run(CMD, Duration.ofSeconds(5)).stdout())
                .containsExactly("bbbb", "cccc");

        FakeDockerProcess q = new FakeDockerProcess();
        q.writeOut("aaaa\nbbbb\ncccc\n"); // 끝 8바이트 = "bb\ncccc\n" — 반쪽 "bb"는 버린다
        q.exit(0);
        DockerCommand.Output out = new DockerCommand(c -> q, 8).run(CMD, Duration.ofSeconds(5));
        assertThat(out.stdout()).containsExactly("cccc");
        assertThat(out.truncated()).isTrue();
    }

    @Test
    void 남긴_첫_바이트가_한글_가운데여도_깨진_글자가_남지_않는다() throws IOException {
        FakeDockerProcess p = new FakeDockerProcess();
        p.writeOut("가나다\n라마\n"); // 가나다(9바이트)\n 라마(6바이트)\n = 17바이트, 끝 9바이트 = "다\n라마\n"의 뒷부분
        p.exit(0);

        DockerCommand.Output out = new DockerCommand(c -> p, 9).run(CMD, Duration.ofSeconds(5));

        assertThat(out.stdout()).containsExactly("라마");
    }

    @Test
    void 실행하지_못하면_예외() {
        DockerCommand cmd = new DockerCommand(c -> {
            throw new IOException("CreateProcess error=2");
        });

        assertThatThrownBy(() -> cmd.run(CMD, Duration.ofSeconds(5))).isInstanceOf(IOException.class);
    }

    private static String line(int i) {
        String head = String.format("line-%06d ", i);
        return head + "x".repeat(99 - head.length()) + "\n";
    }

    private static List<String> readerThreadsAlive() {
        List<String> names = new ArrayList<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && t.getName().startsWith(DockerCommand.THREAD_PREFIX)) names.add(t.getName());
        }
        return names;
    }

    private static void awaitNoReaderThreads() throws InterruptedException {
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (!readerThreadsAlive().isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(readerThreadsAlive()).isEmpty();
    }

    /**
     * 트리를 끝내도 파이프가 닫히지 않는 프로세스 — read와 close가 둘 다 release까지 막힌다(Windows 파이프의 close 동작).
     * destroyForcibly는 프로세스만 끝난 것으로 만든다.
     */
    private static final class StuckPipeProcess extends Process {

        final CountDownLatch release = new CountDownLatch(1);
        private final CountDownLatch exited = new CountDownLatch(1);
        private final InputStream stuck = new InputStream() {
            @Override
            public int read() {
                await();
                return -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                await();
                return -1;
            }

            @Override
            public void close() {
                await();
            }
        };

        private void await() {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return stuck;
        }

        @Override
        public InputStream getErrorStream() {
            return stuck;
        }

        @Override
        public int waitFor() throws InterruptedException {
            exited.await();
            return 137;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return exited.await(timeout, unit);
        }

        @Override
        public int exitValue() {
            if (exited.getCount() != 0) throw new IllegalThreadStateException("아직 실행 중");
            return 137;
        }

        @Override
        public boolean isAlive() {
            return exited.getCount() != 0;
        }

        @Override
        public void destroy() {
            exited.countDown();
        }

        @Override
        public Process destroyForcibly() {
            exited.countDown();
            return this;
        }

        @Override
        public Stream<ProcessHandle> descendants() {
            return Stream.empty();
        }
    }
}
