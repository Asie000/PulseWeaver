package com.pulseweaver.common;

public class ApiException extends RuntimeException {
    private final int status;
    private final int code;

    public ApiException(int status, String message) {
        this(status, status, message);
    }

    public ApiException(int status, int code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int getStatus() { return status; }
    public int getCode() { return code; }

    public static ApiException badRequest(String message) { return new ApiException(400, message); }
    public static ApiException notFound(String message) { return new ApiException(404, message); }
    public static ApiException unauthorized(String message) { return new ApiException(401, message); }
}
