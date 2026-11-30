package com.popogonry.hackforge.labsession.dto;

import java.time.Instant;

import com.popogonry.hackforge.labsession.service.TargetLocations.TargetLocation;

/** openapi.yaml `TargetLocationResponse` */
public record TargetLocationResponse(String path, Instant at) {

	public static TargetLocationResponse from(TargetLocation location) {
		return new TargetLocationResponse(location.path(), location.at());
	}

}
