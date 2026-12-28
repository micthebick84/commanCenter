package com.hamonsoft.netismaker.workrecord;

/** 카드가 속한 카탈로그 레포. */
public record CardRepo(long catalogId, String alias, String ownerRepo, String gitUrl, String defaultBranch) {}
