package com.aiforge.backend.exception;


public class InvalidRefreshTokenException
        extends RuntimeException {


    public InvalidRefreshTokenException(String message) {

        super(message);

    }

}