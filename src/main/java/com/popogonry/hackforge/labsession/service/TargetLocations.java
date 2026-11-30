package com.popogonry.hackforge.labsession.service;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * 공격 대상 iframe 안의 마지막 이동 경로(ADR 035). gateway가 기록하고 실습 화면 주소창이 조회한다.
 * 세션별로 하나만 메모리에 둔다. 백엔드를 다시 띄우면 사라지고, 세션이 끝나면 reconciler가 지운다
 */
@Component
@RequiredArgsConstructor
public class TargetLocations {

	/** 이보다 긴 경로는 기록하지 않는다(openapi.yaml `TargetLocationResponse.path`) */
	static final int MAX_PATH = 2000;

	private final Map<Long, TargetLocation> locations = new ConcurrentHashMap<>();

	private final Clock clock;

	public void record(long sessionId, String path) {
		if (path.length() <= MAX_PATH) {
			locations.put(sessionId, new TargetLocation(path, clock.instant()));
		}
	}

	public Optional<TargetLocation> latest(long sessionId) {
		return Optional.ofNullable(locations.get(sessionId));
	}

	public void forget(long sessionId) {
		locations.remove(sessionId);
	}

	/** {@code path}: {@code /}로 시작하는 경로와 질의 문자열 */
	public record TargetLocation(String path, Instant at) {
	}

}
