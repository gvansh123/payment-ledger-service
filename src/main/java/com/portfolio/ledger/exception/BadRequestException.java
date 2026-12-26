package com.portfolio.ledger.exception;

import org.springframework.http.HttpStatus;

public class BadRequestException extends ApiException {
    public BadRequestException(String code) {
        super(HttpStatus.BAD_REQUEST, code);
    }
}
