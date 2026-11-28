package com.bhagwat.scm.paymentService.readmodel;

import com.bhagwat.scm.paymentService.entity.wallet.EnterpriseWallet;
import com.bhagwat.scm.paymentService.entity.wallet.IndividualWallet;
import com.bhagwat.scm.paymentService.entity.wallet.WalletTransaction;
import com.bhagwat.scm.paymentService.entity.wallet.WalletTransfer;
import jakarta.annotation.PostConstruct;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.service.spi.EventListenerRegistry;
import org.hibernate.event.spi.*;
import org.hibernate.persister.entity.EntityPersister;
import org.springframework.stereotype.Component;

/**
 * Writes an outbox row for every insert, update and delete of wallets, transfers and ledger entries,
 * whichever service class made the change. Runs during the Hibernate flush, inside the business transaction.
 * Bulk JPQL deletes do not pass through here; callers of those write a PURGE entry themselves.
 */
@Component
public class ReadModelChangeListener implements PostInsertEventListener, PostUpdateEventListener, PostDeleteEventListener {

    private final EntityManagerFactory emf;
    private final OutboxWriter outbox;

    public ReadModelChangeListener(EntityManagerFactory emf, OutboxWriter outbox) {
        this.emf = emf;
        this.outbox = outbox;
    }

    @PostConstruct
    void register() {
        EventListenerRegistry r = emf.unwrap(SessionFactoryImplementor.class)
                .getServiceRegistry().getService(EventListenerRegistry.class);
        r.appendListeners(EventType.POST_INSERT, this);
        r.appendListeners(EventType.POST_UPDATE, this);
        r.appendListeners(EventType.POST_DELETE, this);
    }

    @Override public void onPostInsert(PostInsertEvent e) { record(e.getEntity(), PaymentOutbox.Change.UPSERT); }
    @Override public void onPostUpdate(PostUpdateEvent e) { record(e.getEntity(), PaymentOutbox.Change.UPSERT); }
    @Override public void onPostDelete(PostDeleteEvent e) { record(e.getEntity(), PaymentOutbox.Change.DELETE); }
    @Override public boolean requiresPostCommitHandling(EntityPersister persister) { return false; }

    void record(Object entity, PaymentOutbox.Change change) {
        Object state = change == PaymentOutbox.Change.DELETE ? null : entity;
        if (entity instanceof IndividualWallet w) {
            outbox.write(PaymentOutbox.Aggregate.INDIVIDUAL_WALLET, w.getWalletId(), change, state);
        } else if (entity instanceof EnterpriseWallet w) {
            outbox.write(PaymentOutbox.Aggregate.ENTERPRISE_WALLET, w.getWalletId(), change, state);
        } else if (entity instanceof WalletTransfer t) {
            outbox.write(PaymentOutbox.Aggregate.WALLET_TRANSFER, t.getTransferId(), change, state);
        } else if (entity instanceof WalletTransaction t) {
            outbox.write(PaymentOutbox.Aggregate.WALLET_TRANSACTION, t.getTransactionId(), change, state);
        }
    }
}
