package com.hamonsoft.netismaker.workrecord;

/** 줄 하나 — 어느 PC의 어느 체크아웃에 있는 어느 브랜치인가. */
public record LineKey(long deviceId, String checkoutId, String branch) {}
