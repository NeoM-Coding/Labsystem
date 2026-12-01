package xyz.jasenon.lab.common.rpc;

import java.io.Serial;
import java.io.Serializable;

public record RpcResult<T>(T data, RpcError error) implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    public RpcResult {
        if (data != null && error != null) {
            throw new IllegalArgumentException("RPC result cannot contain both data and error");
        }
    }

    public boolean successful() {
        return error == null;
    }

    /** Optional is an access API, never part of the serialized wire contract. */
    public java.util.Optional<T> dataOption() {
        return java.util.Optional.ofNullable(data);
    }

    public java.util.Optional<RpcError> errorOption() {
        return java.util.Optional.ofNullable(error);
    }

    public <U> RpcResult<U> map(java.util.function.Function<? super T, ? extends U> mapper) {
        java.util.Objects.requireNonNull(mapper);
        return successful() ? success(mapper.apply(data)) : failure(error);
    }

    public <U> U fold(java.util.function.Function<? super RpcError, ? extends U> onFailure,
                      java.util.function.Function<? super T, ? extends U> onSuccess) {
        java.util.Objects.requireNonNull(onFailure);
        java.util.Objects.requireNonNull(onSuccess);
        return successful() ? onSuccess.apply(data) : onFailure.apply(error);
    }

    public static <T> RpcResult<T> success(T data) {
        return new RpcResult<>(data, null);
    }

    public static RpcResult<Void> success() {
        return new RpcResult<>(null, null);
    }

    public static <T> RpcResult<T> failure(RpcError error) {
        if (error == null) {
            throw new IllegalArgumentException("RPC error is required");
        }
        return new RpcResult<>(null, error);
    }

    public static <T> RpcResult<T> rejected(xyz.jasenon.lab.common.error.ErrorCode code) {
        return rejected(code, code.message());
    }

    public static <T> RpcResult<T> rejected(xyz.jasenon.lab.common.error.ErrorCode code, String message) {
        if (code.httpStatus() >= 500) throw new IllegalArgumentException("rejected requires a business error");
        return failure(new RpcError(code.code(), code.type(), code.httpStatus(),
                message == null || message.isBlank() ? code.message() : message, null));
    }
}
