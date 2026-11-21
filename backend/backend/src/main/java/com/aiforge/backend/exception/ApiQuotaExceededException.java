package com.aiforge.backend.exception;

public class ApiQuotaExceededException extends RuntimeException {

    public ApiQuotaExceededException(String message) {
        super(message);
    }
}