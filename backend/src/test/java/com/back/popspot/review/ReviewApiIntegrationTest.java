package com.back.popspot.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.back.popspot.domain.goods.entity.*;
import com.back.popspot.domain.goods.repository.*;
import com.back.popspot.domain.goods.service.GoodsOrderService;
import com.back.popspot.domain.payment.client.TossPaymentsClient;
import com.back.popspot.domain.payment.repository.PaymentRepository;
import com.back.popspot.domain.popupStore.dto.PopupStoreCreateRequest;
import com.back.popspot.domain.popupStore.entity.*;
import com.back.popspot.domain.popupStore.repository.PopupStoreRepository;
import com.back.popspot.domain.popupStore.repository.ReservationSlotRepository;
import com.back.popspot.domain.user.entity.User;
import com.back.popspot.domain.user.repository.UserRepository;
import com.back.popspot.global.redis.RedisKeys;
import com.back.popspot.global.security.jwt.JwtTokenProvider;
import com.back.popspot.support.IntegrationTestSupport;

/** Opt-in review regressions: use an isolated DB and POPSPOT_REVIEW_TESTS=true. */
@EnabledIfEnvironmentVariable(named = "POPSPOT_REVIEW_TESTS", matches = "true")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ReviewApiIntegrationTest extends IntegrationTestSupport {

    @Autowired UserRepository users;
    @Autowired PopupStoreRepository popups;
    @Autowired ReservationSlotRepository slots;
    @Autowired GoodsRepository goods;
    @Autowired GoodsOrderRepository orders;
    @Autowired PaymentRepository payments;
    @Autowired GoodsOrderService orderService;
    @Autowired JwtTokenProvider jwt;
    @Autowired StringRedisTemplate redis;
    @Autowired TossPaymentsClient toss;

    User buyer;
    User host;
    PopupStore popup;
    Goods product;
    String token;

    @BeforeEach
    void seed() {
        String suffix = UUID.randomUUID().toString();
        host = users.save(User.create("host-" + suffix + "@example.test", "Review host"));
        buyer = users.save(User.create("buyer-" + suffix + "@example.test", "Review buyer"));
        LocalDateTime now = LocalDateTime.now();
        popup = popups.save(PopupStore.of(host, new PopupStoreCreateRequest(
            "Review popup", "Seoul", PopupFeeType.FREE, null,
            now.plusHours(1), now.plusDays(2), now.plusDays(1), now.plusDays(3), null, "API fixture")));
        product = goods.save(Goods.register(popup, "Review goods", 5000, 10, "API fixture"));
        token = jwt.createAccessToken(buyer.getId(), buyer.getEmail(), buyer.getName());
    }

    String orderBody(String key, int quantity) {
        return objectMapper.writeValueAsString(Map.of(
            "items", List.of(Map.of("goodsId", product.getId(), "quantity", quantity)),
            "idempotencyKey", key, "receiverName", "Review buyer", "receiverPhone", "01000000000",
            "postalCode", "12345", "address", "Test address"));
    }

    tools.jackson.databind.JsonNode createOrder() throws Exception {
        String response = mockMvc.perform(post("/api/v1/goods-orders")
                .header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .content(orderBody(UUID.randomUUID().toString(), 2)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data");
    }

    @Test
    void orderApiPersistsAndReplaysWithoutDoubleStockDecrement() throws Exception {
        String body = orderBody(UUID.randomUUID().toString(), 2);
        String first = mockMvc.perform(post("/api/v1/goods-orders")
            .header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.data.amount").value(10000))
            .andReturn().getResponse().getContentAsString();
        String second = mockMvc.perform(post("/api/v1/goods-orders")
            .header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertThat(objectMapper.readTree(second).path("data").path("goodsOrderId").asLong())
            .isEqualTo(objectMapper.readTree(first).path("data").path("goodsOrderId").asLong());
        assertThat(goods.findById(product.getId()).orElseThrow().getStock()).isEqualTo(8);
    }

    @Test
    void rejectsAnonymousOrder() throws Exception {
        mockMvc.perform(post("/api/v1/goods-orders").contentType(MediaType.APPLICATION_JSON)
            .content(orderBody(UUID.randomUUID().toString(), 2))).andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsInvalidQuantityAndLeavesStockUntouched() throws Exception {
        mockMvc.perform(post("/api/v1/goods-orders").header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content(orderBody(UUID.randomUUID().toString(), 0)))
            .andExpect(status().isBadRequest());
        assertThat(goods.findById(product.getId()).orElseThrow().getStock()).isEqualTo(10);
    }

    @Test
    void rejectsAnotherUsersOrderDetail() throws Exception {
        long id = createOrder().path("goodsOrderId").asLong();
        String otherToken = jwt.createAccessToken(host.getId(), host.getEmail(), host.getName());
        mockMvc.perform(get("/api/v1/goods-orders/{id}", id)
            .header("Authorization", "Bearer " + otherToken)).andExpect(status().isForbidden());
    }

    @Test
    void expirationPersistsStatusAndRestocksOnlyOnce() throws Exception {
        long id = createOrder().path("goodsOrderId").asLong();
        GoodsOrder detached = orders.findById(id).orElseThrow();
        detached.setExpiresAt(LocalDateTime.now().minusMinutes(1));
        orders.saveAndFlush(detached);
        orderService.expireOrder(orders.findById(id).orElseThrow(), LocalDateTime.now());
        GoodsOrder reloaded = orders.findById(id).orElseThrow();
        orderService.expireOrder(reloaded, LocalDateTime.now());
        org.assertj.core.api.SoftAssertions.assertSoftly(softly -> {
            softly.assertThat(orders.findById(id).orElseThrow().getStatus()).isEqualTo(GoodsOrderStatus.EXPIRED);
            softly.assertThat(goods.findById(product.getId()).orElseThrow().getStock()).isEqualTo(10);
        });
    }

    @Test
    void expiredGoodsOrderMustNotBePaid() throws Exception {
        var data = createOrder();
        GoodsOrder detached = orders.findById(data.path("goodsOrderId").asLong()).orElseThrow();
        detached.expire();
        orders.saveAndFlush(detached);
        String paymentKey = "review-" + UUID.randomUUID();
        String orderId = data.path("orderId").asString();
        org.mockito.Mockito.doReturn(objectMapper.readTree(objectMapper.writeValueAsString(Map.of(
            "status", "DONE", "paymentKey", paymentKey, "orderId", orderId,
            "totalAmount", 10000, "approvedAt", "2026-10-02T15:00:00+09:00")))).when(toss).confirm(any());
        mockMvc.perform(post("/api/payments/confirm").contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of("paymentKey", paymentKey, "orderId", orderId,
                "amount", 10000, "idempotencyKey", UUID.randomUUID().toString()))))
            .andExpect(status().is4xxClientError());
    }

    @Test
    void rejectedConfirmationCanBeRetriedAfterPgRecovers() throws Exception {
        var data = createOrder();
        String orderId = data.path("orderId").asString();
        String paymentKey = "review-" + UUID.randomUUID();
        String body = objectMapper.writeValueAsString(Map.of("paymentKey", paymentKey, "orderId", orderId,
            "amount", 10000, "idempotencyKey", UUID.randomUUID().toString()));
        when(toss.confirm(any())).thenThrow(new org.springframework.web.client.HttpClientErrorException(
            org.springframework.http.HttpStatus.BAD_REQUEST, "Definite PG rejection"));
        mockMvc.perform(post("/api/payments/confirm").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().is5xxServerError());
        org.mockito.Mockito.doReturn(objectMapper.readTree(objectMapper.writeValueAsString(Map.of(
            "status", "DONE", "paymentKey", paymentKey, "orderId", orderId,
            "totalAmount", 10000, "approvedAt", "2026-10-02T15:00:00+09:00")))).when(toss).confirm(any());
        mockMvc.perform(post("/api/payments/confirm").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isOk());
    }

    @Test
    void capacityUpdateSynchronizesRedisCounter() throws Exception {
        String hostToken = jwt.createAccessToken(host.getId(), host.getEmail(), host.getName());
        String response = mockMvc.perform(post("/host/popups/{id}/slots", popup.getId())
            .header("Authorization", "Bearer " + hostToken).contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of("slotDate", LocalDateTime.now().plusDays(1).toLocalDate().toString(),
                "startTime", "10:00", "capacity", 10))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long slotId = objectMapper.readTree(response).path("data").asLong();
        assertThat(slotId).isPositive();
        assertThat(redis.opsForValue().get(RedisKeys.reservationSlotRemaining(slotId))).isEqualTo("10");
        mockMvc.perform(patch("/host/popups/{id}/slots/{slotId}", popup.getId(), slotId)
            .header("Authorization", "Bearer " + hostToken).contentType(MediaType.APPLICATION_JSON)
            .content("{\"capacity\":1}")).andExpect(status().isOk());
        assertThat(slots.findById(slotId).orElseThrow().getCapacity()).isEqualTo(1);
        assertThat(redis.opsForValue().get(RedisKeys.reservationSlotRemaining(slotId))).isEqualTo("1");
    }
}
