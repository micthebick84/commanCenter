package com.hamonsoft.netismaker.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 인터뷰 claim의 같은 PC 판정 — TCP 상대 주소가 루프백 문자열일 때만 참, 이름 조회는 하지 않는다 (스펙 2026-12-18 §5.1). */
class LoopbackAddressesTest {

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "::1", "0:0:0:0:0:0:0:1"})
    void loopback_literals_are_same_host(String addr) {
        assertThat(LoopbackAddresses.isLoopback(addr)).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "localhost", "my-pc.local"})
    void blank_and_host_names_are_not_loopback(String addr) {
        // 호스트 이름은 이름 조회를 해야 알 수 있다 — 조회하지 않고 거짓으로 본다
        assertThat(LoopbackAddresses.isLoopback(addr)).isFalse();
    }

    @Test
    void other_addresses_are_not_loopback() {
        // 문서용 주소(RFC 5737) — 다른 PC에서 온 요청
        assertThat(LoopbackAddresses.isLoopback("192.0.2.10")).isFalse();
    }
}
