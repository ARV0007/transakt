package com.transakt.transakt.payment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.LinkedHashMap;
import com.transakt.transakt.common.IdempotencyKey;
import com.transakt.transakt.common.IdempotencyKeyRepository;
import com.transakt.transakt.common.ResourceNotFoundException;
import com.transakt.transakt.ledger.EntryDirection;
import com.transakt.transakt.ledger.LedgerEntry;
import com.transakt.transakt.ledger.LedgerEntryRepository;
import com.transakt.transakt.outbox.OutboxEvent;
import com.transakt.transakt.outbox.OutboxEventRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class PaymentService {

    private final PaymentRepository paymentRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final IdempotencyKeyRepository idempotencyKeyRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;

    public PaymentService(PaymentRepository paymentRepository,
                          LedgerEntryRepository ledgerEntryRepository,
                          IdempotencyKeyRepository idempotencyKeyRepository,
                          OutboxEventRepository outboxEventRepository,
                          ObjectMapper objectMapper) {
        this.paymentRepository = paymentRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
        this.idempotencyKeyRepository = idempotencyKeyRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public Payment createPending(Payment payment, String idempotencyKey) {
        payment.setId(UUID.randomUUID().toString());
        payment.setStatus(PaymentStatus.PENDING);
        payment.setCreatedAt(Instant.now());
        Payment saved = paymentRepository.save(payment);

        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            IdempotencyKey key = new IdempotencyKey();
            key.setId(UUID.randomUUID().toString());
            key.setMerchantId(saved.getMerchantId());
            key.setIdempotencyKey(idempotencyKey);
            key.setPaymentId(saved.getId());
            key.setCreatedAt(Instant.now());
            idempotencyKeyRepository.save(key);
        }

        return saved;
    }

    /**
     * One exit on purpose. Both outcomes are terminal and both are news the merchant
     * needs, so both publish an event — writing it twice in two branches is how the
     * two copies drift apart later. Ledger entries stay inside the approved branch:
     * a declined payment moved no money and records no movement.
     */
    @Transactional
    public Payment settle(String paymentId, boolean approved) {
        // Locked, then checked. The request thread and the reconciler can both arrive here
        // for one payment; the second one waits for the first to commit and then finds it
        // already settled. Without this, both would write ledger entries and the merchant
        // would be credited twice.
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found: " + paymentId));
        if (payment.getStatus() != PaymentStatus.PENDING) {
            return payment;
        }

        payment.setStatus(approved ? PaymentStatus.CAPTURED : PaymentStatus.FAILED);
        Payment settled = paymentRepository.save(payment);

        if (approved) {
            LedgerEntry credit = new LedgerEntry();
            credit.setId(UUID.randomUUID().toString());
            credit.setPaymentId(settled.getId());
            credit.setAccount("merchant:" + settled.getMerchantId());
            credit.setDirection(EntryDirection.CREDIT);
            credit.setAmountPaise(settled.getAmountPaise());
            credit.setCreatedAt(Instant.now());
            ledgerEntryRepository.save(credit);

            LedgerEntry debit = new LedgerEntry();
            debit.setId(UUID.randomUUID().toString());
            debit.setPaymentId(settled.getId());
            debit.setAccount("gateway:incoming");
            debit.setDirection(EntryDirection.DEBIT);
            debit.setAmountPaise(settled.getAmountPaise());
            debit.setCreatedAt(Instant.now());
            ledgerEntryRepository.save(debit);
        }

        // Written in THIS transaction, alongside the payment it describes. Either both
        // commit or neither does, so an event can never be lost.
        OutboxEvent event = new OutboxEvent(settled.getId(), "payment.settled");

        // eventId is this row's own primary key, never a fresh UUID. Delivery is
        // at-least-once, so the merchant may receive this event twice; the id is what
        // lets them tell a duplicate from a second payment. A new id per send would
        // deduplicate nothing and would look like it did.
        event.setPayload(settledEvent(event.getId(), settled));

        outboxEventRepository.save(event);
        return settled;
    }

    /**
     * Built by Jackson, never by pasting values into a string: a quote inside a value is
     * escaped instead of ending the string and starting a field of the caller's choosing.
     */
    private String settledEvent(String eventId, Payment settled) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventId", eventId);
        body.put("paymentId", settled.getId());
        body.put("merchantId", settled.getMerchantId());
        body.put("status", settled.getStatus().name());
        body.put("amountPaise", settled.getAmountPaise());
        body.put("currency", settled.getCurrency());
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not write the settlement event", e);
        }
    }

    public Page<Payment> getAllForCaller(String callerMerchantId, boolean isAdmin, Pageable pageable) {
        if (isAdmin) {
            return paymentRepository.findAll(pageable);
        }
        return paymentRepository.findByMerchantId(callerMerchantId, pageable);
    }

    public Payment getById(String id, String callerMerchantId, boolean isAdmin) {
        Payment payment = paymentRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found: " + id));

        if (!isAdmin && !payment.getMerchantId().equals(callerMerchantId)) {
            throw new ResourceNotFoundException("Payment not found: " + id);
        }

        return payment;
    }

    public List<LedgerEntry> getLedgerForPayment(String paymentId, String callerMerchantId, boolean isAdmin) {
        getById(paymentId, callerMerchantId, isAdmin);
        return ledgerEntryRepository.findByPaymentId(paymentId);
    }
}