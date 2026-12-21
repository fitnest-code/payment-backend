package az.fitnest.payment.client;

import az.fitnest.user.grpc.GetUserByIdRequest;
import az.fitnest.user.grpc.GetUsersByIdsRequest;
import az.fitnest.user.grpc.SearchUserIdsByMobileRequest;
import az.fitnest.user.grpc.SearchUserIdsByNameRequest;
import az.fitnest.user.grpc.UserResponse;
import az.fitnest.user.grpc.UserServiceGrpc;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class UserGrpcClient {
    private static final Logger log = LoggerFactory.getLogger(UserGrpcClient.class);

    @GrpcClient("user-backend")
    private UserServiceGrpc.UserServiceBlockingStub stub;

    /** Mobile numbers live in identity-backend, which serves the same UserService contract. */
    @GrpcClient("identity-backend")
    private UserServiceGrpc.UserServiceBlockingStub identityStub;

    /** Every call waits at most this long for user-backend / identity, so one slow hop cannot pin request threads. */
    private static final long DEADLINE_MS = 2_000;

    private UserServiceGrpc.UserServiceBlockingStub users() {
        return stub.withDeadlineAfter(DEADLINE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    public String getUserLanguage(Long userId) {
        if (userId == null) {
            return "az";
        }
        try {
            log.info("[gRPC] Fetching language for userId: {}", userId);
            GetUserByIdRequest request = GetUserByIdRequest.newBuilder()
                    .setUserId(userId)
                    .build();
            UserResponse response = users().getUserById(request);
            String language = response.getLanguage();
            log.info("[gRPC] Found language '{}' for userId: {}", language, userId);
            return (language == null || language.isBlank()) ? "az" : language.toLowerCase();
        } catch (Exception e) {
            log.error("[gRPC] Error fetching language for userId: {}. Defaulting to 'az'. Error: {}", userId, e.getMessage());
            return "az";
        }
    }

    public UserResponse getUser(Long userId) {
        if (userId == null) {
            return null;
        }
        try {
            log.info("[gRPC] Fetching user details for userId: {}", userId);
            GetUserByIdRequest request = GetUserByIdRequest.newBuilder()
                    .setUserId(userId)
                    .build();
            return users().getUserById(request);
        } catch (Exception e) {
            log.error("[gRPC] Error fetching user details for userId: {}. Error: {}", userId, e.getMessage());
            return null;
        }
    }

    /** One batched call (max 500 ids). Throws on failure so callers can fall back, e.g. on UNIMPLEMENTED. */
    public java.util.List<UserResponse> getUsersByIds(java.util.List<Long> userIds) {
        return users().getUsersByIds(GetUsersByIdsRequest.newBuilder().addAllUserIds(userIds).build()).getUsersList();
    }

    /** User ids whose mobile contains the digits of {@code query}; empty when identity is unreachable. */
    public java.util.List<Long> searchUserIdsByMobile(String query) {
        try {
            return identityStub.withDeadlineAfter(DEADLINE_MS, java.util.concurrent.TimeUnit.MILLISECONDS).searchUserIdsByMobile(SearchUserIdsByMobileRequest.newBuilder()
                    .setQuery(query).build()).getUserIdsList();
        } catch (Exception e) {
            log.warn("[gRPC] Owner mobile search failed, searching without it: {}", e.getMessage());
            return java.util.List.of();
        }
    }

    /** Ids of users whose name matches; empty on any failure (owner search is best-effort). */
    public java.util.List<Long> searchUserIdsByName(String query, int limit) {
        try {
            return users().searchUserIdsByName(SearchUserIdsByNameRequest.newBuilder()
                    .setQuery(query).setLimit(limit).build()).getUserIdsList();
        } catch (Exception e) {
            log.warn("[gRPC] Owner name search failed, searching without owners: {}", e.getMessage());
            return java.util.List.of();
        }
    }
}
