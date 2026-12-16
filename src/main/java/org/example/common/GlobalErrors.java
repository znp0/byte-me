package org.example.common;

import jakarta.servlet.http.HttpServletRequest;
import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class GlobalErrors {
    private static final Logger log = LoggerFactory.getLogger(GlobalErrors.class);

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<ApiError> business(BusinessException e, HttpServletRequest r) {
        int status = switch (e.type()) {
            case INVALID -> 400;
            case FORBIDDEN -> 403;
            case NOT_FOUND -> 404;
            case CONFLICT -> 409;
        };
        return error(r, status, e.code(), e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiError> invalid(MethodArgumentNotValidException e, HttpServletRequest r) {
        var fields = e.getBindingResult().getFieldErrors().stream()
                .map(f -> new ApiError.FieldError(f.getField(), f.getDefaultMessage())).toList();
        return ResponseEntity.status(400).cacheControl(CacheControl.noStore())
                .body(new ApiError(400, "VALIDATION_ERROR", "Dữ liệu đầu vào không hợp lệ.", r.getRequestURI(), fields));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class})
    ResponseEntity<ApiError> badRequest(HttpServletRequest r) {
        return error(r, 400, "VALIDATION_ERROR", "JSON hoặc tham số không hợp lệ.");
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ApiError> notFound(HttpServletRequest r) {
        return error(r, 404, "NOT_FOUND", "Không tìm thấy tài nguyên.");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ApiError> method(HttpServletRequest r) {
        return error(r, 405, "METHOD_NOT_ALLOWED", "Method không được hỗ trợ.");
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ApiError> integrity(DataIntegrityViolationException e, HttpServletRequest r) {
        log.warn("Vi phạm ràng buộc dữ liệu tại {}: {}", r.getRequestURI(), e.getMostSpecificCause().getMessage());
        return error(r, 409, "CONFLICT", "Dữ liệu trùng hoặc vi phạm ràng buộc.");
    }

    // Deadlock hoặc hết thời gian chờ khóa của InnoDB: transaction đã rollback, client gửi lại được.
    @ExceptionHandler(PessimisticLockingFailureException.class)
    ResponseEntity<ApiError> lockConflict(PessimisticLockingFailureException e, HttpServletRequest r) {
        log.warn("Tranh chấp khóa tại {}: {}", r.getRequestURI(), e.getMostSpecificCause().getMessage());
        return error(r, 409, "CONCURRENT_UPDATE", "Dữ liệu đang được cập nhật đồng thời, vui lòng thử lại.");
    }

    @ExceptionHandler(CheckoutOverloadedException.class)
    ResponseEntity<ApiError> checkoutOverloaded(CheckoutOverloadedException e, HttpServletRequest r) {
        log.warn("Từ chối Checkout tại {} do {} (hàng đợi quá tải)", r.getRequestURI(), e.reason());
        return serviceUnavailable(r, e.retryAfterSeconds(), "CHECKOUT_OVERLOADED",
                "Hệ thống đặt hàng đang quá tải, vui lòng thử lại sau.");
    }

    @ExceptionHandler({QueryTimeoutException.class, TransactionTimedOutException.class})
    ResponseEntity<ApiError> dbTimeout(RuntimeException e, HttpServletRequest r) {
        log.warn("Hết thời gian chờ truy vấn hoặc giao dịch tại {}: {}", r.getRequestURI(), e.getMessage());
        return serviceUnavailable(r, 1L, "DB_TIMEOUT",
                "Yêu cầu xử lý cơ sở dữ liệu vượt quá thời gian cho phép, vui lòng thử lại sau.");
    }

    @ExceptionHandler({CannotCreateTransactionException.class, DataAccessResourceFailureException.class})
    ResponseEntity<ApiError> connectionFailure(RuntimeException e, HttpServletRequest r) {
        if (hasCause(e, SQLTimeoutException.class, SocketTimeoutException.class)) {
            log.warn("Hết thời gian chờ kết nối hoặc truy vấn JDBC tại {}: {}", r.getRequestURI(), e.getMessage());
            return serviceUnavailable(r, 1L, "DB_TIMEOUT",
                    "Yêu cầu xử lý cơ sở dữ liệu vượt quá thời gian cho phép, vui lòng thử lại sau.");
        }
        log.warn("Cạn pool hoặc không lấy được kết nối DB tại {}: {}", r.getRequestURI(), e.getMessage());
        return serviceUnavailable(r, 1L, "DB_CONNECTION_TIMEOUT",
                "Hệ thống đang cạn kết nối cơ sở dữ liệu, vui lòng thử lại sau.");
    }

    @ExceptionHandler({JpaSystemException.class, TransactionSystemException.class})
    ResponseEntity<ApiError> jpaOrTransactionFailure(RuntimeException e, HttpServletRequest r) {
        if (hasCause(e, TransactionTimedOutException.class, QueryTimeoutException.class,
                SQLTimeoutException.class, SocketTimeoutException.class,
                SQLRecoverableException.class, SQLNonTransientConnectionException.class)
                || hasClosedOrBrokenConnectionCause(e)) {
            log.warn("Hết thời gian chờ JPA hoặc giao dịch tại {}: {}", r.getRequestURI(), e.getMessage());
            return serviceUnavailable(r, 1L, "DB_TIMEOUT",
                    "Yêu cầu xử lý cơ sở dữ liệu vượt quá thời gian cho phép, vui lòng thử lại sau.");
        }
        if (hasCause(e, SQLTransientConnectionException.class)) {
            log.warn("Lỗi kết nối tạm thời từ pool tại {}: {}", r.getRequestURI(), e.getMessage());
            return serviceUnavailable(r, 1L, "DB_CONNECTION_TIMEOUT",
                    "Hệ thống đang cạn kết nối cơ sở dữ liệu, vui lòng thử lại sau.");
        }
        return internal(e, r);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ApiError> media(HttpServletRequest r) {
        return error(r, 415, "UNSUPPORTED_MEDIA_TYPE", "Chỉ hỗ trợ application/json.");
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> internal(Exception e, HttpServletRequest r) {
        log.error("Lỗi không xử lý tại {}", r.getRequestURI(), e);
        return error(r, 500, "INTERNAL_ERROR", "Đã xảy ra lỗi hệ thống.");
    }

    public static ResponseEntity<ApiError> error(HttpServletRequest r, int status, String code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(new ApiError(status, code, message, r.getRequestURI()));
    }

    public static ResponseEntity<ApiError> serviceUnavailable(
            HttpServletRequest r, long retryAfterSeconds, String code, String message) {
        return ResponseEntity.status(503)
                .header("Retry-After", Long.toString(Math.max(1L, retryAfterSeconds)))
                .cacheControl(CacheControl.noStore())
                .body(new ApiError(503, code, message, r.getRequestURI()));
    }

    @SafeVarargs
    private static boolean hasCause(Throwable error, Class<? extends Throwable>... types) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = error;
        while (current != null && visited.add(current)) {
            for (Class<? extends Throwable> type : types) {
                if (type.isInstance(current)) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean hasClosedOrBrokenConnectionCause(Throwable error) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = error;
        while (current != null && visited.add(current)) {
            if (current instanceof SQLException sql) {
                String sqlState = sql.getSQLState();
                if (sqlState != null && sqlState.startsWith("08")) {
                    return true;
                }
                String msg = sql.getMessage();
                if (msg != null) {
                    String lower = msg.toLowerCase(Locale.ROOT);
                    if (lower.contains("connection is closed")
                            || lower.contains("communications link failure")
                            || lower.contains("socket closed")) {
                        return true;
                    }
                }
            }
            current = current.getCause();
        }
        return false;
    }
}
