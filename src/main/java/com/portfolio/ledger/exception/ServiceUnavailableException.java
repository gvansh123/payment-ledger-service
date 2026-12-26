package com.portfolio.ledger.exception;

import org.springframework.http.HttpStatus;

public class ServiceUnavailableException extends ApiException {
    public ServiceUnavailableException(String code) {
        super(HttpStatus.SERVICE_UNAVAILABLE, code);
    }
}
