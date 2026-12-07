package com.aiforge.backend.exception;

import org.apache.catalina.connector.ClientAbortException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotWritableException;

import org.springframework.security.authentication.BadCredentialsException;

import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;


@RestControllerAdvice
public class GlobalExceptionHandler {


    private static final Logger log =
            LoggerFactory.getLogger(
                    GlobalExceptionHandler.class
            );


    // ========================================
    // 404 - RESOURCE NOT FOUND
    // ========================================

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleResourceNotFound(
            ResourceNotFoundException ex
    ) {

        ErrorResponse error =
                new ErrorResponse(
                        LocalDateTime.now(),
                        404,
                        "NOT_FOUND",
                        ex.getMessage()
                );


        return new ResponseEntity<>(
                error,
                HttpStatus.NOT_FOUND
        );
    }


    // ========================================
    // 404 - USER NOT FOUND
    // ========================================

    @ExceptionHandler(UserNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleUserNotFound(
            UserNotFoundException ex
    ) {

        ErrorResponse error =
                new ErrorResponse(
                        LocalDateTime.now(),
                        404,
                        "NOT_FOUND",
                        ex.getMessage()
                );


        return new ResponseEntity<>(
                error,
                HttpStatus.NOT_FOUND
        );
    }


    // ========================================
    // 400 - VALIDATION FAILED
    // ========================================

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidationException(
            MethodArgumentNotValidException ex
    ) {

        Map<String, String> errors =
                new HashMap<>();


        ex.getBindingResult()
                .getFieldErrors()
                .forEach(
                        fieldError ->
                                errors.put(
                                        fieldError.getField(),
                                        fieldError.getDefaultMessage()
                                )
                );


        ErrorResponse response =
                new ErrorResponse(
                        LocalDateTime.now(),
                        400,
                        "VALIDATION_FAILED",
                        errors.toString()
                );


        return new ResponseEntity<>(
                response,
                HttpStatus.BAD_REQUEST
        );
    }


    // ========================================
    // 400 - BAD REQUEST
    // ========================================

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorResponse> handleIllegalArgument(
            IllegalArgumentException ex
    ) {

        ErrorResponse error =
                new ErrorResponse(
                        LocalDateTime.now(),
                        400,
                        "BAD_REQUEST",
                        ex.getMessage()
                );


        return new ResponseEntity<>(
                error,
                HttpStatus.BAD_REQUEST
        );
    }


    // ========================================
    // 401 - INVALID REFRESH TOKEN
    // ========================================

    @ExceptionHandler(InvalidRefreshTokenException.class)
    public ResponseEntity<ErrorResponse> handleInvalidRefreshToken(
            InvalidRefreshTokenException ex
    ) {

        ErrorResponse error =
                new ErrorResponse(
                        LocalDateTime.now(),
                        401,
                        "INVALID_REFRESH_TOKEN",
                        ex.getMessage()
                );


        return new ResponseEntity<>(
                error,
                HttpStatus.UNAUTHORIZED
        );
    }


    // ========================================
    // 401 - BAD CREDENTIALS
    // ========================================

    @ExceptionHandler(BadCredentialsException.class)
    public ResponseEntity<ErrorResponse> handleBadCredentials(
            BadCredentialsException ex
    ) {

        ErrorResponse error =
                new ErrorResponse(
                        LocalDateTime.now(),
                        401,
                        "UNAUTHORIZED",
                        "Invalid email or password"
                );


        return new ResponseEntity<>(
                error,
                HttpStatus.UNAUTHORIZED
        );
    }


    // ========================================
    // 403 - SECURITY / FORBIDDEN
    // ========================================

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<ErrorResponse> handleSecurityException(
            SecurityException ex
    ) {

        ErrorResponse error =
                new ErrorResponse(
                        LocalDateTime.now(),
                        403,
                        "FORBIDDEN",
                        ex.getMessage()
                );


        return new ResponseEntity<>(
                error,
                HttpStatus.FORBIDDEN
        );
    }


    // ========================================
    // 409 - DUPLICATE RESOURCE
    // ========================================

    @ExceptionHandler(DuplicateResourceException.class)
    public ResponseEntity<ErrorResponse> handleDuplicateResource(
            DuplicateResourceException ex
    ) {

        ErrorResponse error =
                new ErrorResponse(
                        LocalDateTime.now(),
                        409,
                        "CONFLICT",
                        ex.getMessage()
                );


        return new ResponseEntity<>(
                error,
                HttpStatus.CONFLICT
        );
    }


    // ========================================
    // 409 - FILE LEASE CONFLICT
    // ========================================

    @ExceptionHandler(FileLeaseConflictException.class)
    public ResponseEntity<ErrorResponse> handleFileLeaseConflict(
            FileLeaseConflictException ex
    ) {

        ErrorResponse error =
                new ErrorResponse(
                        LocalDateTime.now(),
                        409,
                        "FILE_LEASE_CONFLICT",
                        ex.getMessage()
                );

        return new ResponseEntity<>(
                error,
                HttpStatus.CONFLICT
        );
    }


    // ========================================
    // 4xx / 5xx - RESPONSE STATUS EXCEPTION
    // ========================================

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ErrorResponse> handleResponseStatusException(
            ResponseStatusException ex
    ) {
        int statusCode = ex.getStatusCode().value();
        String errorName = ex.getStatusCode() instanceof HttpStatus status ? status.name() : "ERROR";
        String message = ex.getReason() != null ? ex.getReason() : ex.getMessage();

        ErrorResponse error =
                new ErrorResponse(
                        LocalDateTime.now(),
                        statusCode,
                        errorName,
                        message
                );

        return new ResponseEntity<>(
                error,
                ex.getStatusCode()
        );
    }


    // ========================================
    // CLIENT DISCONNECT / ABORTED RESPONSE
    // ========================================

    static boolean isClientDisconnect(Throwable ex) {
        Set<Throwable> visited = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = ex;
        while (current != null && visited.add(current)) {
            if (current instanceof AsyncRequestNotUsableException
                    || current instanceof ClientAbortException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    @ExceptionHandler({AsyncRequestNotUsableException.class, ClientAbortException.class})
    public ResponseEntity<Void> handleClientDisconnect(Exception ex) {
        log.debug("Client disconnected before response completed: {}", ex.getMessage());
        return null;
    }

    @ExceptionHandler(HttpMessageNotWritableException.class)
    public ResponseEntity<ErrorResponse> handleHttpMessageNotWritable(
            HttpMessageNotWritableException ex
    ) {
        if (isClientDisconnect(ex)) {
            log.debug("Client disconnected during response serialization: {}", ex.getMessage());
            return null;
        }

        log.error("Response serialization failure", ex);

        ErrorResponse error =
                new ErrorResponse(
                        LocalDateTime.now(),
                        500,
                        "INTERNAL_SERVER_ERROR",
                        "An unexpected error occurred."
                );

        return new ResponseEntity<>(
                error,
                HttpStatus.INTERNAL_SERVER_ERROR
        );
    }

    // ========================================
    // 500 - GENERAL ERROR
    // ========================================

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleGeneralException(
            Exception ex
    ) {
        if (isClientDisconnect(ex)) {
            log.debug("Client disconnected during request handling: {}", ex.getMessage());
            return null;
        }

        // Full internal error only server logs me.
        // Client ko DB/path/JPA/internal details nahi milenge.

        log.error(
                "Unhandled application exception",
                ex
        );


        ErrorResponse error =
                new ErrorResponse(
                        LocalDateTime.now(),
                        500,
                        "INTERNAL_SERVER_ERROR",
                        "An unexpected error occurred."
                );


        return new ResponseEntity<>(
                error,
                HttpStatus.INTERNAL_SERVER_ERROR
        );
    }
}