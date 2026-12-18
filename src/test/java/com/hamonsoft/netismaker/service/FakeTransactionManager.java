package com.hamonsoft.netismaker.service;

import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 시험용 트랜잭션 관리자 — DB 없이 시작·커밋만 흉내 낸다. Mockito 목과 달리 {@link AbstractPlatformTransactionManager}가
 * 스레드의 트랜잭션 표시({@code TransactionSynchronizationManager.isActualTransactionActive()}·{@code isCurrentTransactionReadOnly()})를
 * 실제로 켜고 끄므로, "이 코드가 트랜잭션 안·밖에서 도는가"를 시험이 볼 수 있다.
 */
public class FakeTransactionManager extends AbstractPlatformTransactionManager {

    private final AtomicInteger begun = new AtomicInteger();
    private volatile boolean lastReadOnly;

    /** 시작한 트랜잭션 수. */
    public int begun() {
        return begun.get();
    }

    /** 마지막에 시작한 트랜잭션이 읽기 전용이었는지. */
    public boolean lastReadOnly() {
        return lastReadOnly;
    }

    @Override
    protected Object doGetTransaction() {
        return new Object();
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
        begun.incrementAndGet();
        lastReadOnly = definition.isReadOnly();
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
        // DB 없음
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
        // DB 없음
    }
}
