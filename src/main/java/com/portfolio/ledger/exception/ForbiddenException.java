package com.portfolio.ledger.exception;

import org.springframework.http.HttpStatus;

public class ForbiddenException extends ApiException {
    public ForbiddenException(String code) {
        super(HttpStatus.FORBIDDEN, code);
    }
}
