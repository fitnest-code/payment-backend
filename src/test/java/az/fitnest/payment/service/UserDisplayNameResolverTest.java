package az.fitnest.payment.service;

import az.fitnest.payment.client.UserGrpcClient;
import az.fitnest.user.grpc.UserResponse;
import io.grpc.Status;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

class UserDisplayNameResolverTest {
    private final UserGrpcClient client = mock(UserGrpcClient.class);
    private final UserDisplayNameResolver resolver = new UserDisplayNameResolver(client);

    private static UserResponse user(long id, String f, String l) {
        return UserResponse.newBuilder().setUserId(id).setFirstName(f).setLastName(l).build();
    }

    @Test
    void oneBatchedCallForDistinctIds() {
        when(client.getUsersByIds(List.of(1L, 2L))).thenReturn(List.of(user(1, "Ali", "Aliyev"), user(2, "", "")));
        var cache = resolver.buildNameCache(Arrays.asList(1L, 2L, 1L, null));
        assertEquals(java.util.Map.of(1L, "Ali Aliyev"), cache);
        verify(client, times(1)).getUsersByIds(anyList());
        verify(client, never()).getUser(anyLong());
    }

    @Test
    void fallsBackToPerUserWhenBatchUnimplemented() {
        when(client.getUsersByIds(anyList())).thenThrow(Status.UNIMPLEMENTED.asRuntimeException());
        when(client.getUser(1L)).thenReturn(user(1, "Ali", "Aliyev"));
        assertEquals(java.util.Map.of(1L, "Ali Aliyev"), resolver.buildNameCache(List.of(1L)));
    }

    @Test
    void otherFailuresDoNotThrow() {
        when(client.getUsersByIds(anyList())).thenThrow(Status.UNAVAILABLE.asRuntimeException());
        assertEquals(java.util.Map.of(), resolver.buildNameCache(List.of(1L)));
        verify(client, never()).getUser(anyLong());
    }
}
