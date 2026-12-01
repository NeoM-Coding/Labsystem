package xyz.jasenon.lab.web.response;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import xyz.jasenon.lab.common.util.R;

public class DiyResponseEntity<T extends R<?>> extends ResponseEntity<T> {

    /** Map a completed RPC outcome without throwing a second business exception. */
    public static <V> DiyResponseEntity<R<Object>> fromRpc(xyz.jasenon.lab.common.rpc.RpcResult<V> result) {
        if (result == null) {
            var code = xyz.jasenon.lab.common.error.ErrorCode.INVALID_RPC_RESPONSE;
            return of(R.fail(code.httpStatus(), code.code(), code.message()));
        }
        return result.fold(error -> of(R.fail(error.status(), error.code(), error.message(), error.data())
                        .withTraceId(error.traceId())),
                value -> of(R.success((Object) value)));
    }

    private DiyResponseEntity(T data){
        super(
                data,
                HttpStatusCode.valueOf(data.getHttpStatus())
        );
    }

    public static <T extends R<?>> DiyResponseEntity<T> of(T data){
        if (data.getTraceId() == null) data.withTraceId(xyz.jasenon.lab.observability.context.TraceContext.traceId());
        return new DiyResponseEntity<>(data);
    }
}
