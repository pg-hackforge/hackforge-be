package com.popogonry.hackforge.labsession.cluster;

import java.util.function.Consumer;

import lombok.extern.slf4j.Slf4j;

/**
 * exec의 exit code. client-java {@code ExecProcess}는 exit code(channel 3)를 받으면 스스로 연결을 닫으며 stdin 닫기 frame을 한 번 더
 * 보낸다. 서버가 그 전에 연결을 닫았으면 이 쓰기가 실패하고, client-java는 받아 둔 exit code를 연결 오류 값
 * ({@link KubernetesLabCluster#EXEC_CONNECTION_FAILED})으로 덮어쓴다(client-java 28.0.0까지, hackforge-be #60).
 * 덮어쓰기 직전에 불리는 {@code onUnhandledError}로 등록해, 그때 이미 받은 exit code를 남긴다
 */
@Slf4j
final class ExecExitCode implements Consumer<Throwable> {

	private volatile Process process;

	private volatile int received = -1;

	void watch(Process process) {
		this.process = process;
	}

	@Override
	public void accept(Throwable ex) {
		Process watched = process;
		// isAlive가 false여도 exit code 없이 닫힌 경우는 -1이다
		if (watched != null && !watched.isAlive() && watched.exitValue() >= 0) {
			received = watched.exitValue();
			log.debug("exec가 exit code {}로 끝난 뒤 연결 닫기 실패: {}", received, ex.toString());
			return;
		}
		log.warn("exec 연결 오류", ex);
	}

	/** 끝난 process의 exit code. 덮어쓰이기 전 값이 있으면 그 값 */
	int value() {
		int kept = received;
		return kept >= 0 ? kept : process.exitValue();
	}

}
