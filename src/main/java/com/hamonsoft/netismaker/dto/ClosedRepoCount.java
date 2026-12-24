package com.hamonsoft.netismaker.dto;

/** 종료 작업이 있는 레포 하나 — 화면에 보이는 이름(별칭, 없으면 레포 경로)과 종료 작업 수. */
public record ClosedRepoCount(String name, Long count) {}
