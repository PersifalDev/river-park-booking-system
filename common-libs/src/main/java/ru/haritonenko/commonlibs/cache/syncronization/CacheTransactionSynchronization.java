package ru.haritonenko.commonlibs.cache.syncronization;

import org.springframework.transaction.support.TransactionSynchronization;

@FunctionalInterface
public interface CacheTransactionSynchronization extends TransactionSynchronization {
    @Override
    void afterCommit();
}
