package com.portfolio.ledger.exception;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

public final class ProblemResponseWriter {
    private static final Logger log = LoggerFactory.getLogger(ProblemResponseWriter.class);

    private ProblemResponseWriter() {
    }

    public static void write(ObjectMapper mapper, HttpServletRequest request, HttpServletResponse response,
                             HttpStatus status, String detail, String code) {
        if (response.isCommitted()) {
            log.warn("Cannot write security problem: response already committed");
            return;
        }
        try {
            response.resetBuffer();
            response.setStatus(status.value());
        } catch (IllegalStateException failure) {
            log.warn("Could not prepare security problem ({})", failure.getClass().getSimpleName());
            return;
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", code);
        problem.setProperty("path", request.getRequestURI());
        String json;
        try {
            json = mapper.writeValueAsString(problem);
        } catch (JsonProcessingException | RuntimeException failure) {
            log.warn("Could not serialize security problem ({})", failure.getClass().getSimpleName());
            json = "{\"type\":\"about:blank\",\"title\":\"Error\",\"status\":" + status.value()
                    + ",\"detail\":\"Error response unavailable\",\"code\":\"ERROR_RESPONSE_UNAVAILABLE\"}";
        }
        if (response.isCommitted()) {
            log.warn("Cannot write security problem: response already committed");
            return;
        }
        try {
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            byte[] content = json.getBytes(Charset.forName(response.getCharacterEncoding()));
            response.setContentLength(content.length);
            try {
                response.getOutputStream().write(content);
            } catch (IllegalStateException writerAlreadySelected) {
                response.getWriter().write(json);
            }
        } catch (IOException | IllegalStateException failure) {
            log.warn("Could not write security problem ({})", failure.getClass().getSimpleName());
        }
    }
}
