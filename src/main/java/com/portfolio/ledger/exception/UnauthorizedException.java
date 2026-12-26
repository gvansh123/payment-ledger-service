package com.portfolio.ledger.exception;

import org.springframework.http.HttpStatus;

public class UnauthorizedException extends ApiException {
    public UnauthorizedException(String code) {
        super(HttpStatus.UNAUTHORIZED, code);
    }
}
