package az.fitnest.payment.client;

import az.fitnest.order.grpc.UserSubscriptionServiceGrpc;
import az.fitnest.order.grpc.AssignSubscriptionToUserRequest;
import az.fitnest.order.grpc.AssignSubscriptionToUserResponse;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component
public class UserSubscriptionGrpcClient {
    private static final Logger log = LoggerFactory.getLogger(UserSubscriptionGrpcClient.class);
    @GrpcClient("order-backend")
    private UserSubscriptionServiceGrpc.UserSubscriptionServiceBlockingStub stub;

    public AssignSubscriptionToUserResponse assignSubscriptionToUser(Long userId, Long planId, Long optionId, Boolean autoPaymentEnabled) {
        return assignSubscriptionToUser(userId, planId, optionId, autoPaymentEnabled, null, null, null);
    }

    /** Purchase fields let order-backend find the subscription again when that payment is refunded. */
    public AssignSubscriptionToUserResponse assignSubscriptionToUser(Long userId, Long planId, Long optionId,
                                                                     Boolean autoPaymentEnabled,
                                                                     String purchasePaymentProvider,
                                                                     String purchasePaymentOrderId,
                                                                     Integer purchaseBnplTerm) {
        AssignSubscriptionToUserRequest request = AssignSubscriptionToUserRequest.newBuilder()
                .setUserId(userId)
                .setPlanId(planId)
                .setOptionId(optionId)
                .setAutoPaymentEnabled(autoPaymentEnabled != null ? autoPaymentEnabled : false)
                .setPurchasePaymentProvider(purchasePaymentProvider != null ? purchasePaymentProvider : "")
                .setPurchasePaymentOrderId(purchasePaymentOrderId != null ? purchasePaymentOrderId : "")
                .setPurchaseBnplTerm(purchaseBnplTerm != null ? purchaseBnplTerm : 0)
                .build();
        log.info("[gRPC] Sending AssignSubscriptionToUser request: userId={}, planId={}, optionId={}, autoPaymentEnabled={}", userId, planId, optionId, autoPaymentEnabled);
        try {
            AssignSubscriptionToUserResponse response = stub.assignSubscriptionToUser(request);
            log.info("[gRPC] Received AssignSubscriptionToUser response: subscriptionId={}, userId={}, bonusMonths={}, campaignApplied={}, campaignId={}",
                    response.getSubscriptionId(), response.getUserId(), response.getBonusMonths(), response.getCampaignApplied(), response.getCampaignId());
            return response;
        } catch (Exception e) {
            log.error("[gRPC] Error during AssignSubscriptionToUser request: userId={}, planId={}, optionId={}", userId, planId, optionId, e);
            throw e;
        }
    }

    public AssignSubscriptionToUserResponse assignSubscriptionToUser(Long userId, Long planId, Long optionId) {
        return assignSubscriptionToUser(userId, planId, optionId, false);
    }

    /** Böl ödə assignment: records the rail on the subscription (payment_method BIRBANK_BOL_ODE). */
    public AssignSubscriptionToUserResponse assignBolOdeSubscription(Long userId, Long planId, Long optionId, String orderRef) {
        return stub.assignSubscriptionToUser(AssignSubscriptionToUserRequest.newBuilder()
                .setUserId(userId).setPlanId(planId).setOptionId(optionId)
                .setPurchasePaymentProvider("KAPITAL_BOL_ODE")
                .setPurchasePaymentOrderId(orderRef == null ? "" : orderRef)
                .setPaymentMethod("BIRBANK_BOL_ODE")
                .build());
    }

    public az.fitnest.order.grpc.ActiveSubscriptionResponse getActiveSubscription(Long userId) {
        return stub.withDeadlineAfter(2, java.util.concurrent.TimeUnit.SECONDS).getActiveSubscription(
                az.fitnest.order.grpc.GetActiveSubscriptionRequest.newBuilder().setUserId(userId).build());
    }

    /** PO: a new purchase is allowed only when both the standard and the home gym visits are used up. */
    public static boolean blocksNewPurchase(az.fitnest.order.grpc.ActiveSubscriptionResponse sub) {
        boolean spent = sub.getRemainingLimit() <= 0 && !sub.getHomeGymMode();
        return java.util.Set.of("ACTIVE", "FROZEN").contains(sub.getSubscriptionStatus()) && !spent;
    }

    public void terminateActiveFreeze(Long subscriptionId) {
        terminateActiveFreeze(subscriptionId, null);
    }

    /**
     * Terminate active freeze by subscription id and/or user id (pass null subscriptionId to use userId only).
     */
    public void terminateActiveFreeze(Long subscriptionId, Long userId) {
        log.info("[gRPC] Terminating active freeze subscriptionId={} userId={}", subscriptionId, userId);
        try {
            az.fitnest.order.grpc.TerminateActiveFreezeRequest.Builder builder =
                    az.fitnest.order.grpc.TerminateActiveFreezeRequest.newBuilder()
                            .setReason("PAYMENT_REFUND_CANCEL");
            if (subscriptionId != null && subscriptionId > 0) {
                builder.setSubscriptionId(subscriptionId);
            }
            if (userId != null && userId > 0) {
                builder.setUserId(userId);
            }
            stub.terminateActiveFreeze(builder.build());
            log.info("[gRPC] Active freeze terminate requested subscriptionId={} userId={}", subscriptionId, userId);
        } catch (Exception e) {
            log.error("[gRPC] Failed to terminate active freeze subscriptionId={} userId={}", subscriptionId, userId, e);
            throw e instanceof RuntimeException re ? re : new RuntimeException(e);
        }
    }
}
