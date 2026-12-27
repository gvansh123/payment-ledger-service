package com.portfolio.ledger.ledger;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Repository
public class LedgerEntryRepository {
    @PersistenceContext
    private EntityManager entityManager;

    @Transactional
    public void saveAll(List<LedgerEntry> entries) {
        entries.forEach(entityManager::persist);
    }

    @Transactional(readOnly = true)
    public boolean existsByAccountId(UUID accountId) {
        return !entityManager.createQuery(
                        "select e.id from LedgerEntry e where e.account.id = :accountId", UUID.class)
                .setParameter("accountId", accountId)
                .setMaxResults(1)
                .getResultList().isEmpty();
    }

    @Transactional(readOnly = true)
    public List<LedgerEntry> findAllByTransfer_IdOrderByCreatedAtAsc(UUID transferId) {
        return entityManager.createQuery(
                        "select e from LedgerEntry e where e.transfer.id = :transferId order by e.createdAt asc",
                        LedgerEntry.class)
                .setParameter("transferId", transferId)
                .getResultList();
    }

    @Transactional(readOnly = true)
    public List<LedgerEntry> findAllByJournalTransaction_IdOrderByCreatedAtAsc(UUID journalTransactionId) {
        return entityManager.createQuery(
                        "select e from LedgerEntry e where e.journalTransaction.id = :journalTransactionId "
                                + "order by e.createdAt asc",
                        LedgerEntry.class)
                .setParameter("journalTransactionId", journalTransactionId)
                .getResultList();
    }

    @Transactional(readOnly = true)
    public List<LedgerEntry> findAllByAccount_IdOrderByCreatedAtDesc(UUID accountId) {
        return entityManager.createQuery(
                        "select e from LedgerEntry e where e.account.id = :accountId order by e.createdAt desc",
                        LedgerEntry.class)
                .setParameter("accountId", accountId)
                .getResultList();
    }

    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<LedgerEntry> findPageByAccountId(
            UUID accountId, org.springframework.data.domain.Pageable pageable) {
        var query = entityManager.createQuery(
                "select e from LedgerEntry e join fetch e.journalTransaction "
                        + "left join fetch e.transfer "
                        + "where e.account.id = :accountId order by e.createdAt desc, e.id desc",
                LedgerEntry.class);
        query.setParameter("accountId", accountId);
        query.setFirstResult(Math.toIntExact(pageable.getOffset()));
        query.setMaxResults(pageable.getPageSize());
        var count = entityManager.createQuery(
                "select count(e) from LedgerEntry e where e.account.id = :accountId", Long.class)
                .setParameter("accountId", accountId)
                .getSingleResult();
        return new org.springframework.data.domain.PageImpl<>(query.getResultList(), pageable, count);
    }
}
