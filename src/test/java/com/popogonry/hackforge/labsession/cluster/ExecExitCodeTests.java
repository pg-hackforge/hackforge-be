package com.popogonry.hackforge.labsession.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import io.kubernetes.client.Exec;
import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.util.WebSocketStreamHandler;

/**
 * 실제 client-java {@code ExecProcess}에 exec 상태(channel 3)와 연결 실패를 차례로 넣는다. exit code를 받은 뒤 client-java가 보내는
 * stdin 닫기 frame이나 close frame 쓰기가 실패하는 경우다(hackforge-be #60)
 */
class ExecExitCodeTests {

	@Test
	void keepsExitCodeReceivedBeforeConnectionFailure() throws IOException {
		ExecExitCode exitCode = new ExecExitCode();
		TestProcess process = new TestProcess(exitCode);
		exitCode.watch(process);

		status(process, "{\"status\":\"Success\"}");
		process.handler().failure(new SocketException("현재 연결은 사용자의 호스트 시스템의 소프트웨어의 의해 중단되었습니다"));

		// client-java는 받은 exit code를 연결 오류 값으로 덮어쓴다
		assertThat(process.exitValue()).isEqualTo(KubernetesLabCluster.EXEC_CONNECTION_FAILED);
		assertThat(exitCode.value()).isZero();
	}

	@Test
	void keepsNonZeroExitCode() throws IOException {
		ExecExitCode exitCode = new ExecExitCode();
		TestProcess process = new TestProcess(exitCode);
		exitCode.watch(process);

		status(process, """
				{"status":"Failure","reason":"NonZeroExitCode","details":{"causes":[{"reason":"ExitCode","message":"1"}]}}""");
		process.handler().failure(new SocketException("connection reset"));

		assertThat(exitCode.value()).isEqualTo(1);
	}

	@Test
	void connectionFailureWithoutExitCodeStaysFailure() throws IOException {
		ExecExitCode exitCode = new ExecExitCode();
		TestProcess process = new TestProcess(exitCode);
		exitCode.watch(process);

		process.handler().failure(new SocketException("connection reset"));

		assertThat(exitCode.value()).isEqualTo(KubernetesLabCluster.EXEC_CONNECTION_FAILED);
	}

	@Test
	void exitCodeWithoutFailure() throws IOException {
		ExecExitCode exitCode = new ExecExitCode();
		TestProcess process = new TestProcess(exitCode);
		exitCode.watch(process);

		status(process, "{\"status\":\"Success\"}");

		assertThat(exitCode.value()).isZero();
	}

	private static void status(TestProcess process, String json) {
		byte[] body = json.getBytes(StandardCharsets.UTF_8);
		byte[] message = new byte[body.length + 1];
		message[0] = 3;
		System.arraycopy(body, 0, message, 1, body.length);
		process.handler().bytesMessage(new ByteArrayInputStream(message));
	}

	/** {@code getHandler()}가 protected라 하위 클래스로 꺼낸다 */
	private static final class TestProcess extends Exec.ExecProcess {

		TestProcess(ExecExitCode exitCode) throws IOException {
			super(new ApiClient(), exitCode);
		}

		WebSocketStreamHandler handler() {
			return getHandler();
		}

	}

}
