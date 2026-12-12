package io.hackathon.common.exception;

public class HttpException extends RuntimeException {

    private final int statusCode;
    private final String errorCode;

    public HttpException(
            int statusCode,
            String errorCode,
            String message
    ) {
        super(message);
        this.statusCode = statusCode;
        this.errorCode = errorCode;
    }

    public int getStatusCode() {
        return statusCode;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public static HttpException badRequest(
            String code,
            String message
    ) {
        return new HttpException(400, code, message);
    }

    public static HttpException unauthorized(
            String code,
            String message
    ) {
        return new HttpException(401, code, message);
    }

    public static HttpException forbidden(
            String code,
            String message
    ) {
        return new HttpException(403, code, message);
    }

    public static HttpException notFound(
            String code,
            String message
    ) {
        return new HttpException(404, code, message);
    }

    public static HttpException conflict(
            String code,
            String message
    ) {
        return new HttpException(409, code, message);
    }
}