package com.urlshortener.web;

import com.urlshortener.service.AliasTakenException;
import com.urlshortener.service.CodeExhaustedException;
import com.urlshortener.service.LinkNotFoundException;
import com.urlshortener.service.ReservedAliasException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.stream.Collectors;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(LinkNotFoundException.class)
    public ProblemDetail handleNotFound(LinkNotFoundException e) {
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.NOT_FOUND);
        problem.setTitle("Link not found");
        problem.setDetail("No active link exists for code '" + e.getCode() + "'");
        return problem;
    }

    @ExceptionHandler(AliasTakenException.class)
    public ProblemDetail handleAliasTaken(AliasTakenException e) {
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.CONFLICT);
        problem.setTitle("Alias already taken");
        problem.setDetail("The alias '" + e.getAlias() + "' is already in use");
        return problem;
    }

    /**
     * 503 rather than 500, because the request is genuinely retryable: nothing about it was
     * wrong, we simply failed to find a free name in the budget we allowed ourselves.
     *
     * <p>This handler is Phase 1 scaffolding. Phase 2 makes the condition unreachable.
     */
    @ExceptionHandler(CodeExhaustedException.class)
    public ProblemDetail handleExhausted(CodeExhaustedException e) {
        log.error("code generation exhausted its retry budget", e);
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.SERVICE_UNAVAILABLE);
        problem.setTitle("Could not allocate a short code");
        problem.setDetail("Please retry.");
        return problem;
    }

    /**
     * 400 rather than 409. The alias is not taken — it is not allowed. Telling the user
     * "already in use" would be a lie they could disprove, and would send them retrying
     * variations of a name that will never be accepted.
     */
    @ExceptionHandler(ReservedAliasException.class)
    public ProblemDetail handleReservedAlias(ReservedAliasException e) {
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
        problem.setTitle("Alias is reserved");
        problem.setDetail("The alias '" + e.getAlias() + "' falls inside the range reserved "
                + "for automatically generated codes. Use a different length, or include a "
                + "hyphen or underscore.");
        return problem;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleValidation(MethodArgumentNotValidException e) {
        String detail = e.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .collect(Collectors.joining("; "));
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
        problem.setTitle("Invalid request");
        problem.setDetail(detail);
        return problem;
    }
}
