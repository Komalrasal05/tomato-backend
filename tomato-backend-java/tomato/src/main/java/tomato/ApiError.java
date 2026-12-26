package tomato;

public final class ApiError extends RuntimeException {
  public final int status;
  public final String code;
  public ApiError(int status, String code, String message) {
    super(message);
    this.status = status;
    this.code = code;
  }
  static ApiError invalid(String m) { return new ApiError(400, "VALIDATION_ERROR", m); }
  static ApiError forbidden() { return new ApiError(403, "FORBIDDEN", "You do not have access to this resource."); }
  static ApiError notFound(String what) { return new ApiError(404, "NOT_FOUND", what + " was not found."); }
  static ApiError conflict(String code, String m) { return new ApiError(409, code, m); }
}
