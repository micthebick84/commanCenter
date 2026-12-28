package com.hamonsoft.netismaker.entity;

/** 직접 작업 카드에 걸린 GitLab MR의 상태. 카드에 적을 MR을 고를 때 이 선언 순서를 쓴다. */
public enum MrState {
    OPEN, MERGED, CLOSED
}
