package dev.dsbon.realworld.server;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An error the API reports to the caller, in RealWorld's single error shape:
 * {@code {"errors": {"field": ["message", ...]}}}.
 *
 * <p>Thrown from anywhere in request handling and turned into a response in
 * one place, so no handler can forget the envelope.
 */
final class ApiError extends RuntimeException {

  private final int status;
  private final Map<String, List<String>> errors;

  ApiError(int status, Map<String, List<String>> errors) {
    super(status + " " + errors, null, false, false);
    this.status = status;
    this.errors = errors;
  }

  static ApiError of(int status, String field, String message) {
    Map<String, List<String>> errors = new LinkedHashMap<>();
    errors.put(field, List.of(message));
    return new ApiError(status, errors);
  }

  static ApiError unauthorized(String reason) {
    return of(401, "token", reason);
  }

  static ApiError notFound(String resource) {
    return of(404, resource, "not found");
  }

  static ApiError forbidden(String resource) {
    return of(403, resource, "forbidden");
  }

  static ApiError conflict(String field) {
    return of(409, field, "has already been taken");
  }

  int status() {
    return status;
  }

  Map<String, List<String>> errors() {
    return errors;
  }

  /** Collects field errors so a request reports every problem at once, not the first one. */
  static final class Validation {
    private final Map<String, List<String>> errors = new LinkedHashMap<>();

    void add(String field, String message) {
      errors.computeIfAbsent(field, k -> new java.util.ArrayList<>()).add(message);
    }

    void throwIfAny() {
      if (!errors.isEmpty()) {
        throw new ApiError(422, errors);
      }
    }
  }
}
