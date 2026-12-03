package dev.dsbon.realworld.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.dsbon.realworld.server.Store.Article;
import dev.dsbon.realworld.server.Store.Comment;
import dev.dsbon.realworld.server.Store.User;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The RealWorld API: routing, validation, authorisation and rendering.
 *
 * <p>Behaviour follows the RealWorld backend specification and the upstream
 * Hurl suite that encodes it (gothinkster/realworld, specs/api/hurl). Where the
 * spec is silent, the choice is written down next to the code that makes it.
 *
 * <p>The order of checks inside every handler is part of the contract and is
 * the same everywhere: authenticate (401), find the resource (404), check
 * ownership (403), validate the payload (422), then act.
 */
final class ConduitApi {

  /** A request with the {@code /api} prefix already removed from the path. */
  record Request(
      String method,
      List<String> path,
      Map<String, String> query,
      String authorization,
      String rawBody) {}

  /** A response; a null body means "no content". */
  record Response(int status, JsonNode body) {}

  private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
  private static final int MIN_PASSWORD_LENGTH = 8;
  private static final int DEFAULT_LIMIT = 20;
  private static final DateTimeFormatter TIMESTAMP =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  private final Store store;
  private final ObjectMapper json;

  ConduitApi(Store store, ObjectMapper json) {
    this.store = store;
    this.json = json;
  }

  Response handle(Request request) {
    try {
      return route(request);
    } catch (ApiError error) {
      ObjectNode body = json.createObjectNode();
      body.set("errors", json.valueToTree(error.errors()));
      return new Response(error.status(), body);
    }
  }

  // ---------------------------------------------------------------- routing

  private Response route(Request r) {
    List<String> p = r.path();
    String m = r.method();

    if (p.equals(List.of("users"))) {
      return only(m, "POST", () -> register(r));
    }
    if (p.equals(List.of("users", "login"))) {
      return only(m, "POST", () -> login(r));
    }
    if (p.equals(List.of("user"))) {
      return switch (m) {
        case "GET" -> currentUser(r);
        case "PUT" -> updateUser(r);
        default -> methodNotAllowed();
      };
    }
    if (p.size() == 2 && p.get(0).equals("profiles")) {
      return only(m, "GET", () -> profile(r, p.get(1)));
    }
    if (p.size() == 3 && p.get(0).equals("profiles") && p.get(2).equals("follow")) {
      return switch (m) {
        case "POST" -> follow(r, p.get(1), true);
        case "DELETE" -> follow(r, p.get(1), false);
        default -> methodNotAllowed();
      };
    }
    if (p.equals(List.of("articles"))) {
      return switch (m) {
        case "GET" -> listArticles(r);
        case "POST" -> createArticle(r);
        default -> methodNotAllowed();
      };
    }
    // Checked before /articles/{slug}: "feed" is a reserved slug for this reason.
    if (p.equals(List.of("articles", "feed"))) {
      return only(m, "GET", () -> feed(r));
    }
    if (p.size() == 2 && p.get(0).equals("articles")) {
      return switch (m) {
        case "GET" -> getArticle(r, p.get(1));
        case "PUT" -> updateArticle(r, p.get(1));
        case "DELETE" -> deleteArticle(r, p.get(1));
        default -> methodNotAllowed();
      };
    }
    if (p.size() == 3 && p.get(0).equals("articles") && p.get(2).equals("favorite")) {
      return switch (m) {
        case "POST" -> favorite(r, p.get(1), true);
        case "DELETE" -> favorite(r, p.get(1), false);
        default -> methodNotAllowed();
      };
    }
    if (p.size() == 3 && p.get(0).equals("articles") && p.get(2).equals("comments")) {
      return switch (m) {
        case "GET" -> listComments(r, p.get(1));
        case "POST" -> addComment(r, p.get(1));
        default -> methodNotAllowed();
      };
    }
    if (p.size() == 4 && p.get(0).equals("articles") && p.get(2).equals("comments")) {
      return only(m, "DELETE", () -> deleteComment(r, p.get(1), p.get(3)));
    }
    if (p.equals(List.of("tags"))) {
      return only(m, "GET", this::tags);
    }
    throw ApiError.notFound("route");
  }

  private interface Handler {
    Response run();
  }

  private Response only(String method, String allowed, Handler handler) {
    return method.equals(allowed) ? handler.run() : methodNotAllowed();
  }

  private Response methodNotAllowed() {
    throw ApiError.of(405, "method", "not allowed");
  }

  // ------------------------------------------------------------------ users

  private Response register(Request r) {
    JsonNode user = envelope(r, "user");
    var v = new ApiError.Validation();
    String username = requiredString(user, "username", v);
    String email = requiredString(user, "email", v);
    String password = requiredString(user, "password", v);
    if (email != null && !EMAIL.matcher(email).matches()) {
      v.add("email", "is invalid");
    }
    if (password != null && password.length() < MIN_PASSWORD_LENGTH) {
      v.add("password", "is too short (minimum is 8 characters)");
    }
    v.throwIfAny();

    // Uniqueness is checked after shape validation: a 409 promises the payload
    // was otherwise acceptable.
    if (store.userByUsername(username).isPresent()) {
      throw ApiError.conflict("username");
    }
    if (store.userByEmail(email).isPresent()) {
      throw ApiError.conflict("email");
    }
    User created = store.createUser(username, email, password);
    return new Response(201, userBody(created, store.issueToken(created)));
  }

  private Response login(Request r) {
    JsonNode user = envelope(r, "user");
    var v = new ApiError.Validation();
    String email = requiredString(user, "email", v);
    String password = requiredString(user, "password", v);
    if (email != null && !EMAIL.matcher(email).matches()) {
      v.add("email", "is invalid");
    }
    v.throwIfAny();

    // One answer for "no such account" and "wrong password": telling them apart
    // would let anyone enumerate registered emails.
    User found =
        store
            .userByEmail(email)
            .filter(u -> store.passwordMatches(u, password))
            .orElseThrow(() -> ApiError.of(401, "credentials", "invalid"));
    return new Response(200, userBody(found, store.issueToken(found)));
  }

  private Response currentUser(Request r) {
    User user = requireUser(r);
    return new Response(200, userBody(user, token(r)));
  }

  private Response updateUser(Request r) {
    User user = requireUser(r);
    JsonNode changes = envelope(r, "user");
    var v = new ApiError.Validation();

    String username = null;
    String email = null;
    String password = null;
    if (changes.has("username")) {
      username = requiredString(changes, "username", v);
    }
    if (changes.has("email")) {
      email = requiredString(changes, "email", v);
      if (email != null && !EMAIL.matcher(email).matches()) {
        v.add("email", "is invalid");
      }
    }
    if (changes.has("password")) {
      password = requiredString(changes, "password", v);
      if (password != null && password.length() < MIN_PASSWORD_LENGTH) {
        v.add("password", "is too short (minimum is 8 characters)");
      }
    }
    String bio = optionalString(changes, "bio", v);
    String image = optionalString(changes, "image", v);
    v.throwIfAny();

    String newUsername = username;
    String newEmail = email;
    if (newUsername != null
        && store.userByUsername(newUsername).filter(u -> u.id != user.id).isPresent()) {
      throw ApiError.conflict("username");
    }
    if (newEmail != null
        && store.userByEmail(newEmail).filter(u -> u.id != user.id).isPresent()) {
      throw ApiError.conflict("email");
    }

    // A partial update: only keys that were sent change anything.
    if (newUsername != null) {
      user.username = newUsername;
    }
    if (newEmail != null) {
      user.email = newEmail;
    }
    if (password != null) {
      store.setPassword(user, password);
    }
    if (changes.has("bio")) {
      user.bio = bio;
    }
    if (changes.has("image")) {
      user.image = image;
    }
    return new Response(200, userBody(user, token(r)));
  }

  // --------------------------------------------------------------- profiles

  private Response profile(Request r, String username) {
    Optional<User> viewer = optionalUser(r);
    User user = store.userByUsername(username).orElseThrow(() -> ApiError.notFound("profile"));
    return new Response(200, wrap("profile", profileBody(user, viewer.orElse(null))));
  }

  private Response follow(Request r, String username, boolean follow) {
    User viewer = requireUser(r);
    User target = store.userByUsername(username).orElseThrow(() -> ApiError.notFound("profile"));
    if (follow) {
      viewer.following.add(target.id);
    } else {
      viewer.following.remove(target.id);
    }
    return new Response(200, wrap("profile", profileBody(target, viewer)));
  }

  // --------------------------------------------------------------- articles

  private Response listArticles(Request r) {
    User viewer = optionalUser(r).orElse(null);
    Map<String, String> q = r.query();

    Predicate<Article> filter = a -> true;
    if (q.containsKey("tag")) {
      String tag = q.get("tag");
      filter = filter.and(a -> a.tags.contains(tag));
    }
    if (q.containsKey("author")) {
      // An unknown author is an empty page, not a 404: the filter matched nothing.
      long authorId = store.userByUsername(q.get("author")).map(u -> u.id).orElse(-1L);
      filter = filter.and(a -> a.authorId == authorId);
    }
    if (q.containsKey("favorited")) {
      long fanId = store.userByUsername(q.get("favorited")).map(u -> u.id).orElse(-1L);
      filter = filter.and(a -> a.favoritedBy.contains(fanId));
    }
    return page(store.articles(filter), q, viewer);
  }

  private Response feed(Request r) {
    User viewer = requireUser(r);
    return page(store.articles(a -> viewer.following.contains(a.authorId)), r.query(), viewer);
  }

  private Response page(List<Article> matching, Map<String, String> query, User viewer) {
    int limit = nonNegativeInt(query, "limit", DEFAULT_LIMIT);
    int offset = nonNegativeInt(query, "offset", 0);

    ArrayNode items = json.createArrayNode();
    matching.stream()
        .skip(offset)
        .limit(limit)
        // List items omit the body: the spec keeps list payloads small.
        .forEach(a -> items.add(articleBody(a, viewer, false)));

    ObjectNode body = json.createObjectNode();
    body.set("articles", items);
    // The total matching the filters, not the size of this page.
    body.put("articlesCount", matching.size());
    return new Response(200, body);
  }

  private Response createArticle(Request r) {
    User author = requireUser(r);
    JsonNode input = envelope(r, "article");
    var v = new ApiError.Validation();
    String title = requiredString(input, "title", v);
    String description = requiredString(input, "description", v);
    String body = requiredString(input, "body", v);
    List<String> tags = input.has("tagList") ? tagList(input, v) : List.of();
    v.throwIfAny();

    Article article = store.createArticle(author, title, description, body, tags);
    return new Response(201, wrap("article", articleBody(article, author, true)));
  }

  private Response getArticle(Request r, String slug) {
    User viewer = optionalUser(r).orElse(null);
    Article article = findArticle(slug);
    return new Response(200, wrap("article", articleBody(article, viewer, true)));
  }

  private Response updateArticle(Request r, String slug) {
    User user = requireUser(r);
    Article article = findArticle(slug);
    if (article.authorId != user.id) {
      throw ApiError.forbidden("article");
    }
    JsonNode changes = envelope(r, "article");
    var v = new ApiError.Validation();
    String title = changes.has("title") ? requiredString(changes, "title", v) : null;
    String description =
        changes.has("description") ? requiredString(changes, "description", v) : null;
    String body = changes.has("body") ? requiredString(changes, "body", v) : null;
    // Absent tagList keeps the tags; [] clears them; null is rejected as ambiguous.
    List<String> tags = changes.has("tagList") ? tagList(changes, v) : null;
    v.throwIfAny();

    if (title != null && !title.equals(article.title)) {
      store.retitle(article, title);
    }
    if (description != null) {
      article.description = description;
    }
    if (body != null) {
      article.body = body;
    }
    if (tags != null) {
      article.tags = tags;
    }
    store.touch(article);
    return new Response(200, wrap("article", articleBody(article, user, true)));
  }

  private Response deleteArticle(Request r, String slug) {
    User user = requireUser(r);
    Article article = findArticle(slug);
    if (article.authorId != user.id) {
      throw ApiError.forbidden("article");
    }
    store.deleteArticle(article);
    return new Response(204, null);
  }

  private Response favorite(Request r, String slug, boolean favorite) {
    User user = requireUser(r);
    Article article = findArticle(slug);
    // Idempotent in both directions: favouriting twice still counts once.
    if (favorite) {
      article.favoritedBy.add(user.id);
    } else {
      article.favoritedBy.remove(user.id);
    }
    return new Response(200, wrap("article", articleBody(article, user, true)));
  }

  // --------------------------------------------------------------- comments

  private Response listComments(Request r, String slug) {
    User viewer = optionalUser(r).orElse(null);
    Article article = findArticle(slug);
    ArrayNode items = json.createArrayNode();
    store.comments(article).forEach(c -> items.add(commentBody(c, viewer)));
    ObjectNode body = json.createObjectNode();
    body.set("comments", items);
    return new Response(200, body);
  }

  private Response addComment(Request r, String slug) {
    User author = requireUser(r);
    Article article = findArticle(slug);
    JsonNode input = envelope(r, "comment");
    var v = new ApiError.Validation();
    String text = requiredString(input, "body", v);
    v.throwIfAny();

    Comment comment = store.addComment(article, author, text);
    return new Response(201, wrap("comment", commentBody(comment, author)));
  }

  private Response deleteComment(Request r, String slug, String rawId) {
    User user = requireUser(r);
    Article article = findArticle(slug);
    long id;
    try {
      id = Long.parseLong(rawId);
    } catch (NumberFormatException e) {
      throw ApiError.notFound("comment");
    }
    Comment comment = store.comment(article, id).orElseThrow(() -> ApiError.notFound("comment"));
    if (comment.authorId != user.id) {
      throw ApiError.forbidden("comment");
    }
    store.deleteComment(comment);
    return new Response(204, null);
  }

  // ------------------------------------------------------------------- tags

  private Response tags() {
    ObjectNode body = json.createObjectNode();
    body.set("tags", json.valueToTree(store.tags()));
    return new Response(200, body);
  }

  // ---------------------------------------------------------- authentication

  private Optional<String> tokenOf(Request r) {
    String header = r.authorization();
    if (header == null || header.isBlank()) {
      return Optional.empty();
    }
    // RealWorld's scheme is literally "Token <value>", not "Bearer".
    if (!header.startsWith("Token ")) {
      throw ApiError.unauthorized("is invalid");
    }
    return Optional.of(header.substring("Token ".length()).strip());
  }

  private String token(Request r) {
    return tokenOf(r).orElseThrow();
  }

  private User requireUser(Request r) {
    String token = tokenOf(r).orElseThrow(() -> ApiError.unauthorized("is missing"));
    return store.userForToken(token).orElseThrow(() -> ApiError.unauthorized("is invalid"));
  }

  /**
   * Optional authentication for public reads: no header means anonymous, but a
   * header that is present and wrong is still a 401 rather than being silently
   * downgraded to anonymous.
   */
  private Optional<User> optionalUser(Request r) {
    Optional<String> token = tokenOf(r);
    if (token.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        store.userForToken(token.get()).orElseThrow(() -> ApiError.unauthorized("is invalid")));
  }

  private Article findArticle(String slug) {
    return store.articleBySlug(slug).orElseThrow(() -> ApiError.notFound("article"));
  }

  // ------------------------------------------------------------- validation

  private JsonNode envelope(Request r, String key) {
    JsonNode root;
    if (r.rawBody() == null || r.rawBody().isBlank()) {
      throw ApiError.of(422, key, "can't be blank");
    }
    try {
      root = json.readTree(r.rawBody());
    } catch (Exception e) {
      throw ApiError.of(422, "request", "is not valid JSON");
    }
    JsonNode inner = root == null ? null : root.get(key);
    if (inner == null || !inner.isObject()) {
      throw ApiError.of(422, key, "can't be blank");
    }
    return inner;
  }

  /** Present, a string, and not blank once trimmed; otherwise "can't be blank". */
  private static String requiredString(JsonNode node, String field, ApiError.Validation v) {
    JsonNode value = node.get(field);
    if (value == null || !value.isTextual() || value.asText().isBlank()) {
      v.add(field, "can't be blank");
      return null;
    }
    return value.asText();
  }

  /** Nullable profile fields: an empty string is normalised to null. */
  private static String optionalString(JsonNode node, String field, ApiError.Validation v) {
    JsonNode value = node.get(field);
    if (value == null || value.isNull()) {
      return null;
    }
    if (!value.isTextual()) {
      v.add(field, "must be a string");
      return null;
    }
    return value.asText().isBlank() ? null : value.asText();
  }

  private static List<String> tagList(JsonNode node, ApiError.Validation v) {
    JsonNode value = node.get("tagList");
    if (value == null || !value.isArray()) {
      v.add("tagList", "must be an array of strings");
      return null;
    }
    List<String> tags = new ArrayList<>();
    for (JsonNode tag : value) {
      if (!tag.isTextual()) {
        v.add("tagList", "must be an array of strings");
        return null;
      }
      tags.add(tag.asText());
    }
    return Store.normaliseTags(tags);
  }

  private static int nonNegativeInt(Map<String, String> query, String name, int fallback) {
    String raw = query.get(name);
    if (raw == null) {
      return fallback;
    }
    try {
      int value = Integer.parseInt(raw);
      if (value >= 0) {
        return value;
      }
    } catch (NumberFormatException ignored) {
      // fall through to the 422
    }
    throw ApiError.of(422, name, "must be a non-negative integer");
  }

  // -------------------------------------------------------------- rendering

  private ObjectNode wrap(String key, JsonNode value) {
    ObjectNode node = json.createObjectNode();
    node.set(key, value);
    return node;
  }

  private ObjectNode userBody(User user, String token) {
    ObjectNode u = json.createObjectNode();
    u.put("email", user.email);
    u.put("token", token);
    u.put("username", user.username);
    u.put("bio", user.bio);
    u.put("image", user.image);
    return wrap("user", u);
  }

  private ObjectNode profileBody(User user, User viewer) {
    ObjectNode p = json.createObjectNode();
    p.put("username", user.username);
    p.put("bio", user.bio);
    p.put("image", user.image);
    p.put("following", viewer != null && viewer.following.contains(user.id));
    return p;
  }

  private ObjectNode articleBody(Article article, User viewer, boolean includeBody) {
    ObjectNode a = json.createObjectNode();
    a.put("slug", article.slug);
    a.put("title", article.title);
    a.put("description", article.description);
    if (includeBody) {
      a.put("body", article.body);
    }
    a.set("tagList", json.valueToTree(article.tags));
    a.put("createdAt", timestamp(article.createdAt));
    a.put("updatedAt", timestamp(article.updatedAt));
    a.put("favorited", viewer != null && article.favoritedBy.contains(viewer.id));
    a.put("favoritesCount", article.favoritedBy.size());
    a.set("author", profileBody(store.user(article.authorId), viewer));
    return a;
  }

  private ObjectNode commentBody(Comment comment, User viewer) {
    ObjectNode c = json.createObjectNode();
    c.put("id", comment.id);
    c.put("createdAt", timestamp(comment.createdAt));
    c.put("updatedAt", timestamp(comment.createdAt));
    c.put("body", comment.body);
    c.set("author", profileBody(store.user(comment.authorId), viewer));
    return c;
  }

  private static String timestamp(Instant instant) {
    return TIMESTAMP.format(instant);
  }
}
