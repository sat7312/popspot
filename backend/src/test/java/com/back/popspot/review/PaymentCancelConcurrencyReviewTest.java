package com.back.popspot.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.back.popspot.domain.payment.dto.PaymentCancelRequest;
import com.back.popspot.domain.payment.entity.Payment;
import com.back.popspot.domain.payment.entity.PaymentRefund;
import com.back.popspot.domain.payment.entity.PaymentType;
import com.back.popspot.domain.payment.repository.PaymentRepository;
import com.back.popspot.domain.payment.repository.PaymentRefundRepository;
import com.back.popspot.domain.payment.service.PaymentTransactionService;
import com.back.popspot.domain.user.entity.User;
import com.back.popspot.domain.user.repository.UserRepository;
import com.back.popspot.global.exception.BusinessException;
import com.back.popspot.support.IntegrationTestSupport;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

/** Forces two real DB transactions to finish the duplicate-check before either writes. */
@EnabledIfEnvironmentVariable(named = "POPSPOT_REVIEW_TESTS", matches = "true")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PaymentCancelConcurrencyReviewTest extends IntegrationTestSupport {
    @Autowired UserRepository users;
    @Autowired PaymentRepository payments;
    @Autowired PaymentTransactionService transactions;
    @MockitoSpyBean PaymentRefundRepository refunds;
    @PersistenceContext EntityManager entityManager;

    @Test
    void concurrentDifferentKeysShouldRejectOneWithoutDatabaseFailure() throws Exception {
        String suffix = UUID.randomUUID().toString();
        User user = users.save(User.create("payment-" + suffix + "@example.test", "Payment review"));
        Payment payment = Payment.createReady(user, PaymentType.GOODS, "order-" + suffix,
            "Payment review", 1000, "ready-" + suffix);
        payment.complete("pg-" + suffix, LocalDateTime.now());
        payments.saveAndFlush(payment);

        CyclicBarrier barrier = new CyclicBarrier(2);
        doAnswer(invocation -> {
            Optional<PaymentRefund> found = entityManager.createQuery(
                "select r from PaymentRefund r where r.payment.id = :id order by r.id desc", PaymentRefund.class)
                .setParameter("id", payment.getId()).setMaxResults(1).getResultList().stream().findFirst();
            barrier.await(10, TimeUnit.SECONDS);
            return found;
        }).when(refunds).findFirstByPaymentIdOrderByIdDesc(payment.getId());

        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> prepare(payment.getId(), user.getId(), "cancel-a-" + suffix));
            var second = executor.submit(() -> prepare(payment.getId(), user.getId(), "cancel-b-" + suffix));
            int accepted = 0;
            List<Throwable> databaseFailures = new ArrayList<>();
            for (var future : List.of(first, second)) {
                try {
                    if (future.get(20, TimeUnit.SECONDS)) accepted++;
                } catch (ExecutionException exception) {
                    databaseFailures.add(exception.getCause());
                }
            }
            assertThat(databaseFailures).as("concurrent cancellation must reject with a domain error")
                .isEmpty();
            assertThat(accepted).as("only one transaction may prepare an external PG cancel").isEqualTo(1);
        }
    }

    boolean prepare(Long paymentId, Long userId, String key) {
        try {
            return !transactions.prepareCancel(paymentId, userId, new PaymentCancelRequest("Review cancel", key))
                .isCompleted();
        } catch (BusinessException expectedRejection) {
            return false;
        }
    }
}
