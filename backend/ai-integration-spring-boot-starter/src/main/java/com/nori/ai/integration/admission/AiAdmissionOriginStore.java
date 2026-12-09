package com.nori.ai.integration.admission;

import java.util.Optional;

/** 호스트 인스턴스가 공유하는 활성 epoch와 접수 증명 원장입니다. */
public interface AiAdmissionOriginStore {
    record Issuance(String idempotencyKey, String originProof, String path, String fingerprint) {}

    /**
     * 현재 열린 epoch를 확인하고 (epoch, system, subject, nonce)의 첫 결과를 원자적으로 확정합니다.
     * 이미 확정된 nonce는 원래 결과를 반환합니다. epoch가 닫혔거나 일치하지 않으면 빈 결과를 반환합니다.
     */
    Optional<Issuance> issue(long epoch, String system, String subject, String nonce, Issuance candidate);

    /** 현재 열린 epoch와 해당 주체에서 발급한 원래 결과를 조회합니다. */
    Optional<Issuance> find(long epoch, String system, String subject, String idempotencyKey);
}
