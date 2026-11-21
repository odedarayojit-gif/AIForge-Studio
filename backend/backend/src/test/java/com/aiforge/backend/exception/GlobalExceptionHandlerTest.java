package com.aiforge.backend.exception;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import org.springframework.security.authentication.BadCredentialsException;

import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;

import org.springframework.web.bind.MethodArgumentNotValidException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


class GlobalExceptionHandlerTest {


    private GlobalExceptionHandler handler;


    @BeforeEach
    void setUp() {

        handler =
                new GlobalExceptionHandler();
    }


    // ========================================
    // 404 RESOURCE NOT FOUND
    // ========================================

    @Test
    void shouldReturn404ForResourceNotFound() {

        ResourceNotFoundException exception =
                new ResourceNotFoundException(
                        "Resource not found"
                );


        ResponseEntity<ErrorResponse> response =
                handler.handleResourceNotFound(
                        exception
                );


        assertEquals(
                HttpStatus.NOT_FOUND,
                response.getStatusCode()
        );


        assertNotNull(
                response.getBody()
        );
    }


    // ========================================
    // 404 USER NOT FOUND
    // ========================================

    @Test
    void shouldReturn404ForUserNotFound() {

        UserNotFoundException exception =
                new UserNotFoundException(
                        "User not found"
                );


        ResponseEntity<ErrorResponse> response =
                handler.handleUserNotFound(
                        exception
                );


        assertEquals(
                HttpStatus.NOT_FOUND,
                response.getStatusCode()
        );


        assertNotNull(
                response.getBody()
        );
    }


    // ========================================
    // 400 ILLEGAL ARGUMENT
    // ========================================

    @Test
    void shouldReturn400ForIllegalArgument() {

        IllegalArgumentException exception =
                new IllegalArgumentException(
                        "Invalid request"
                );


        ResponseEntity<ErrorResponse> response =
                handler.handleIllegalArgument(
                        exception
                );


        assertEquals(
                HttpStatus.BAD_REQUEST,
                response.getStatusCode()
        );


        assertNotNull(
                response.getBody()
        );
    }


    // ========================================
    // 400 VALIDATION ERROR
    // ========================================

    @Test
    void shouldReturn400ForValidationFailure() {

        BindingResult bindingResult =
                mock(
                        BindingResult.class
                );


        FieldError fieldError =
                new FieldError(
                        "request",
                        "email",
                        "",
                        false,
                        null,
                        null,
                        "Email is required"
                );


        when(
                bindingResult.getFieldErrors()
        ).thenReturn(
                List.of(
                        fieldError
                )
        );


        MethodArgumentNotValidException exception =
                new MethodArgumentNotValidException(
                        null,
                        bindingResult
                );


        ResponseEntity<ErrorResponse> response =
                handler.handleValidationException(
                        exception
                );


        assertEquals(
                HttpStatus.BAD_REQUEST,
                response.getStatusCode()
        );


        assertNotNull(
                response.getBody()
        );
    }


    // ========================================
    // 401 BAD CREDENTIALS
    // ========================================

    @Test
    void shouldReturn401ForBadCredentials() {

        BadCredentialsException exception =
                new BadCredentialsException(
                        "Wrong password"
                );


        ResponseEntity<ErrorResponse> response =
                handler.handleBadCredentials(
                        exception
                );


        assertEquals(
                HttpStatus.UNAUTHORIZED,
                response.getStatusCode()
        );


        assertNotNull(
                response.getBody()
        );
    }


    // ========================================
    // 401 INVALID REFRESH TOKEN
    // ========================================

    @Test
    void shouldReturn401ForInvalidRefreshToken() {

        InvalidRefreshTokenException exception =
                new InvalidRefreshTokenException(
                        "Invalid refresh token"
                );


        ResponseEntity<ErrorResponse> response =
                handler.handleInvalidRefreshToken(
                        exception
                );


        assertEquals(
                HttpStatus.UNAUTHORIZED,
                response.getStatusCode()
        );


        assertNotNull(
                response.getBody()
        );
    }


    // ========================================
    // 403 SECURITY EXCEPTION
    // ========================================

    @Test
    void shouldReturn403ForSecurityException() {

        SecurityException exception =
                new SecurityException(
                        "Access denied"
                );


        ResponseEntity<ErrorResponse> response =
                handler.handleSecurityException(
                        exception
                );


        assertEquals(
                HttpStatus.FORBIDDEN,
                response.getStatusCode()
        );


        assertNotNull(
                response.getBody()
        );
    }


    // ========================================
    // 409 DUPLICATE RESOURCE
    // ========================================

    @Test
    void shouldReturn409ForDuplicateResource() {

        DuplicateResourceException exception =
                new DuplicateResourceException(
                        "Resource already exists"
                );


        ResponseEntity<ErrorResponse> response =
                handler.handleDuplicateResource(
                        exception
                );


        assertEquals(
                HttpStatus.CONFLICT,
                response.getStatusCode()
        );


        assertNotNull(
                response.getBody()
        );
    }


    // ========================================
    // 500 UNKNOWN EXCEPTION
    // ========================================

    @Test
    void shouldReturn500ForUnknownException() {

        Exception exception =
                new RuntimeException(
                        "DATABASE PASSWORD = secret123"
                );


        ResponseEntity<ErrorResponse> response =
                handler.handleGeneralException(
                        exception
                );


        assertEquals(
                HttpStatus.INTERNAL_SERVER_ERROR,
                response.getStatusCode()
        );


        assertNotNull(
                response.getBody()
        );
    }
}