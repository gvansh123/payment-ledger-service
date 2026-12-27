package com.portfolio.ledger.exception;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProblemResponseWriterTest {
    private final ObjectMapper mapper = Jackson2ObjectMapperBuilder.json().build();
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/protected");

    @Test
    void writesFreshResponse() throws Exception {
        var response = new MockHttpServletResponse();
        write(response);
        assertEquals(503, response.getStatus());
        assertTrue(MediaType.APPLICATION_PROBLEM_JSON.isCompatibleWith(
                MediaType.parseMediaType(response.getContentType())));
        assertTrue(response.getContentAsString().contains("AUTHENTICATION_SERVICE_UNAVAILABLE"));
    }

    @Test
    void replacesUncommittedPartialWriterOutput() throws Exception {
        var response = new MockHttpServletResponse();
        response.setContentLength(999);
        response.getWriter().write("partial private output");
        write(response);
        assertEquals(503, response.getStatus());
        assertFalse(response.getContentAsString().contains("partial private output"));
        assertTrue(response.getContentAsString().contains("AUTHENTICATION_SERVICE_UNAVAILABLE"));
        assertEquals(response.getContentAsByteArray().length, response.getContentLength());
    }

    @Test
    void leavesCommittedResponseUnchanged() throws Exception {
        var response = new MockHttpServletResponse();
        response.setStatus(202);
        response.getWriter().write("original");
        response.flushBuffer();
        write(response);
        assertEquals(202, response.getStatus());
        assertEquals("original", response.getContentAsString());
    }

    @Test
    void writingFailureDoesNotReplaceTheOriginalSecurityFailure() throws Exception {
        var response = mock(jakarta.servlet.http.HttpServletResponse.class);
        when(response.getCharacterEncoding()).thenReturn("UTF-8");
        when(response.getOutputStream()).thenThrow(new IOException("sensitive internal detail"));
        assertDoesNotThrow(() -> write(response));
    }

    @Test
    void serializationFailureProducesProblemDetailsWithoutTheSerializer() throws Exception {
        var brokenMapper = mock(ObjectMapper.class);
        when(brokenMapper.writeValueAsString(any()))
                .thenThrow(new JsonProcessingException("private serializer detail") {});
        var response = new MockHttpServletResponse();
        response.getWriter().write("partial private output");

        ProblemResponseWriter.write(brokenMapper, request, response, HttpStatus.SERVICE_UNAVAILABLE,
                "Authentication service unavailable", "AUTHENTICATION_SERVICE_UNAVAILABLE");

        assertEquals(503, response.getStatus());
        assertTrue(MediaType.APPLICATION_PROBLEM_JSON.isCompatibleWith(
                MediaType.parseMediaType(response.getContentType())));
        var fallback = mapper.readTree(response.getContentAsString());
        assertEquals("about:blank", fallback.get("type").asText());
        assertEquals(503, fallback.get("status").asInt());
        assertEquals("Error response unavailable", fallback.get("detail").asText());
        assertEquals("ERROR_RESPONSE_UNAVAILABLE", fallback.get("code").asText());
        assertFalse(response.getContentAsString().contains("private"));
        verify(brokenMapper, times(1)).writeValueAsString(any());
    }

    @Test
    void failedFallbackWriteDoesNotMaskSerializationFailure() throws Exception {
        var brokenMapper = mock(ObjectMapper.class);
        when(brokenMapper.writeValueAsString(any()))
                .thenThrow(new JsonProcessingException("private serializer detail") {});
        var response = mock(jakarta.servlet.http.HttpServletResponse.class);
        when(response.getCharacterEncoding()).thenReturn("UTF-8");
        when(response.getOutputStream()).thenThrow(new IOException("private write detail"));

        assertDoesNotThrow(() -> ProblemResponseWriter.write(brokenMapper, request, response,
                HttpStatus.SERVICE_UNAVAILABLE, "Authentication service unavailable",
                "AUTHENTICATION_SERVICE_UNAVAILABLE"));
        verify(response).setStatus(503);
    }

    @Test
    void serializationFailureDoesNotWriteIfResponseBecameCommitted() throws Exception {
        var brokenMapper = mock(ObjectMapper.class);
        when(brokenMapper.writeValueAsString(any()))
                .thenThrow(new JsonProcessingException("private serializer detail") {});
        var response = mock(jakarta.servlet.http.HttpServletResponse.class);
        when(response.isCommitted()).thenReturn(false, true);

        ProblemResponseWriter.write(brokenMapper, request, response, HttpStatus.SERVICE_UNAVAILABLE,
                "Authentication service unavailable", "AUTHENTICATION_SERVICE_UNAVAILABLE");

        verify(response, never()).getOutputStream();
        verify(response, never()).getWriter();
    }

    @Test
    void runtimeSerializerFailureAlsoProducesAnError() throws Exception {
        var brokenMapper = mock(ObjectMapper.class);
        when(brokenMapper.writeValueAsString(any()))
                .thenThrow(new IllegalStateException("private serializer detail"));
        var response = new MockHttpServletResponse();
        ProblemResponseWriter.write(brokenMapper, request, response, HttpStatus.SERVICE_UNAVAILABLE,
                "Authentication service unavailable", "AUTHENTICATION_SERVICE_UNAVAILABLE");
        assertEquals(503, response.getStatus());
        assertEquals("ERROR_RESPONSE_UNAVAILABLE", mapper.readTree(response.getContentAsString()).get("code").asText());
    }

    private void write(jakarta.servlet.http.HttpServletResponse response) throws IOException {
        ProblemResponseWriter.write(mapper, request, response, HttpStatus.SERVICE_UNAVAILABLE,
                "Authentication service unavailable", "AUTHENTICATION_SERVICE_UNAVAILABLE");
    }
}
