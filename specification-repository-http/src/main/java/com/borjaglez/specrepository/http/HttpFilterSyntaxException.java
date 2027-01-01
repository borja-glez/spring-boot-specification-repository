package com.borjaglez.specrepository.http;

import static org.apiguardian.api.API.Status.STABLE;

import org.apiguardian.api.API;

@API(status = STABLE, since = "1.0.0")
public class HttpFilterSyntaxException extends IllegalArgumentException {
  private static final int MAX_QUOTED_LENGTH = 100;

  private final String rawExpression;
  private final String reason;

  public HttpFilterSyntaxException(String rawExpression, String reason) {
    this(rawExpression, preview(rawExpression), reason);
  }

  private HttpFilterSyntaxException(String rawExpression, String displayExpression, String reason) {
    super("Invalid filter expression '" + displayExpression + "': " + reason);
    this.rawExpression = rawExpression;
    this.reason = reason;
  }

  static HttpFilterSyntaxException valueLimit(String field, String operator, String reason) {
    String displayField = preview(field);
    return new HttpFilterSyntaxException(
        field + ":" + operator,
        displayField + ":" + preview(operator),
        reason + " for field '" + displayField + "'");
  }

  /** Bound client input in error messages without splitting a surrogate pair. */
  static String preview(String input) {
    String text = String.valueOf(input);
    if (text.length() <= MAX_QUOTED_LENGTH) {
      return text;
    }
    int end = MAX_QUOTED_LENGTH;
    if (Character.isHighSurrogate(text.charAt(end - 1))) {
      end--;
    }
    return text.substring(0, end) + "...";
  }

  public String rawExpression() {
    return rawExpression;
  }

  public String reason() {
    return reason;
  }
}
