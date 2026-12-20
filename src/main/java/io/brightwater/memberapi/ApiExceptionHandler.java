package io.brightwater.memberapi;

import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiExceptionHandler {
    @ExceptionHandler(ApiController.NotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> notFound() {
        return Map.of("error", "not_found");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> badRequest() {
        return Map.of("error", "invalid_request");
    }

    @ExceptionHandler(S3IngestionService.ImportFailedException.class)
    @ResponseStatus(HttpStatus.BAD_GATEWAY)
    public Map<String, String> importFailed(S3IngestionService.ImportFailedException exception) {
        return Map.of("error", "import_failed", "run_id", exception.getMessage().replace("S3 import failed; inspect admin status using run ", ""));
    }
}
