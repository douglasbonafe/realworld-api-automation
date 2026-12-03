package dev.dsbon.realworld.server;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The in-memory state of one Conduit instance.
 *
 * <p>Not thread-safe on purpose: {@link ConduitServer} serialises every request
 * through one lock, which is the simplest correct model for a test target and
 * costs nothing at the request rates a test suite produces.
 *
 * <p>Nothing here is persisted. Every server start is a clean instance (plus the
 * optional seed), which is what makes CI runs repeatable.
 */
final class Store {

  static final class User {
    final long id;
    String username;
    String email;
    byte[] salt;
    byte[] passwordHash;
    String bio;
    String image;
    final Set<Long> following = new LinkedHashSet<>();

    User(long id) {
      this.id = id;
    }
  }

  static final class Article {
    final long id;
    final long authorId;
    final Instant createdAt;
    String slug;
    String title;
    String description;
    String body;
    List<String> tags;
    Instant updatedAt;
    final Set<Long> favoritedBy = new LinkedHashSet<>();

    Article(long id, long authorId, Instant createdAt) {
      this.id = id;
      this.authorId = authorId;
      this.createdAt = createdAt;
      this.updatedAt = createdAt;
    }
  }

  static final class Comment {
    final long id;
    final long articleId;
    final long authorId;
    final String body;
    final Instant createdAt;

    Comment(long id, long articleId, long authorId, String body, Instant createdAt) {
      this.id = id;
      this.articleId = articleId;
      this.authorId = authorId;
      this.body = body;
      this.createdAt = createdAt;
    }
  }

  /** Slugs the router claims for itself; an article may never take one. */
  private static final Set<String> RESERVED_SLUGS = Set.of("feed");

  private final Map<Long, User> users = new LinkedHashMap<>();
  private final Map<Long, Article> articles = new LinkedHashMap<>();
  private final Map<Long, Comment> comments = new LinkedHashMap<>();
  private final Map<String, Long> tokens = new LinkedHashMap<>();
  private final SecureRandom random = new SecureRandom();

  private long nextUserId = 1;
  private long nextArticleId = 1;
  private long nextCommentId = 1;
  private Instant lastTimestamp = Instant.EPOCH;

  // ------------------------------------------------------------------ users

  User createUser(String username, String email, String password) {
    User user = new User(nextUserId++);
    user.username = username;
    user.email = email;
    setPassword(user, password);
    users.put(user.id, user);
    return user;
  }

  Optional<User> userByUsername(String username) {
    return users.values().stream().filter(u -> u.username.equals(username)).findFirst();
  }

  Optional<User> userByEmail(String email) {
    return users.values().stream()
        .filter(u -> u.email.equalsIgnoreCase(email))
        .findFirst();
  }

  User user(long id) {
    return users.get(id);
  }

  void setPassword(User user, String password) {
    user.salt = new byte[16];
    random.nextBytes(user.salt);
    user.passwordHash = hash(user.salt, password);
  }

  boolean passwordMatches(User user, String password) {
    return MessageDigest.isEqual(user.passwordHash, hash(user.salt, password));
  }

  /**
   * An opaque bearer token. A fresh one per login, all of them valid until the
   * server stops — the reference server has no expiry because no test needs it.
   */
  String issueToken(User user) {
    byte[] bytes = new byte[24];
    random.nextBytes(bytes);
    String token = HexFormat.of().formatHex(bytes);
    tokens.put(token, user.id);
    return token;
  }

  Optional<User> userForToken(String token) {
    Long id = tokens.get(token);
    return id == null ? Optional.empty() : Optional.ofNullable(users.get(id));
  }

  // --------------------------------------------------------------- articles

  Article createArticle(
      User author, String title, String description, String body, List<String> tags) {
    Article article = new Article(nextArticleId++, author.id, now());
    article.title = title;
    article.description = description;
    article.body = body;
    article.tags = distinct(tags);
    article.slug = uniqueSlug(title, article.id);
    articles.put(article.id, article);
    return article;
  }

  Optional<Article> articleBySlug(String slug) {
    return articles.values().stream().filter(a -> a.slug.equals(slug)).findFirst();
  }

  void retitle(Article article, String title) {
    article.title = title;
    article.slug = uniqueSlug(title, article.id);
  }

  void touch(Article article) {
    article.updatedAt = now();
  }

  void deleteArticle(Article article) {
    articles.remove(article.id);
    comments.values().removeIf(c -> c.articleId == article.id);
  }

  /** Newest first; the id breaks ties between articles created in the same millisecond. */
  List<Article> articles(Predicate<Article> filter) {
    return articles.values().stream()
        .filter(filter)
        .sorted(
            Comparator.comparing((Article a) -> a.createdAt)
                .thenComparingLong(a -> a.id)
                .reversed())
        .toList();
  }

  /** Every tag in use by at least one article, most used first. */
  List<String> tags() {
    Map<String, Integer> counts = new LinkedHashMap<>();
    for (Article article : articles.values()) {
      for (String tag : article.tags) {
        counts.merge(tag, 1, Integer::sum);
      }
    }
    return counts.entrySet().stream()
        .sorted(
            Map.Entry.<String, Integer>comparingByValue()
                .reversed()
                .thenComparing(Map.Entry.comparingByKey()))
        .map(Map.Entry::getKey)
        .toList();
  }

  // --------------------------------------------------------------- comments

  Comment addComment(Article article, User author, String body) {
    Comment comment = new Comment(nextCommentId++, article.id, author.id, body, now());
    comments.put(comment.id, comment);
    return comment;
  }

  Optional<Comment> comment(Article article, long id) {
    Comment comment = comments.get(id);
    return comment != null && comment.articleId == article.id
        ? Optional.of(comment)
        : Optional.empty();
  }

  /** Oldest first: a comment thread reads as a conversation. */
  List<Comment> comments(Article article) {
    return comments.values().stream()
        .filter(c -> c.articleId == article.id)
        .sorted(Comparator.comparingLong(c -> c.id))
        .toList();
  }

  void deleteComment(Comment comment) {
    comments.remove(comment.id);
  }

  // ---------------------------------------------------------------- helpers

  /**
   * The slug rule observed on api.realworld.show, implemented here so the same
   * test suite passes against both targets: strip, lowercase, then replace each
   * character that is not a Unicode letter or digit with one hyphen. Runs are
   * not collapsed.
   *
   * <p>A taken slug gets {@code -2}, {@code -3}, ... appended. The public sandbox
   * does the same with a different starting number; the RealWorld spec only
   * requires that duplicate titles produce distinct slugs.
   */
  static String slugify(String title) {
    return title.strip().toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "-");
  }

  private String uniqueSlug(String title, long ownId) {
    String base = slugify(title);
    if (base.isEmpty()) {
      base = "article";
    }
    String candidate = base;
    int suffix = 2;
    while (RESERVED_SLUGS.contains(candidate) || slugTakenByAnother(candidate, ownId)) {
      candidate = base + "-" + suffix++;
    }
    return candidate;
  }

  private boolean slugTakenByAnother(String slug, long ownId) {
    return articles.values().stream().anyMatch(a -> a.id != ownId && a.slug.equals(slug));
  }

  /**
   * Strictly increasing, millisecond precision. Two writes inside the same
   * millisecond would otherwise share a timestamp, and "updatedAt changed after
   * an update" is part of the contract.
   */
  private Instant now() {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    if (!now.isAfter(lastTimestamp)) {
      now = lastTimestamp.plusMillis(1);
    }
    lastTimestamp = now;
    return now;
  }

  private static List<String> distinct(List<String> tags) {
    return new ArrayList<>(new LinkedHashSet<>(tags));
  }

  private static byte[] hash(byte[] salt, String password) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(salt);
      return digest.digest(password.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is mandatory on every JVM", e);
    }
  }

  static List<String> normaliseTags(List<String> tags) {
    return distinct(tags.stream().map(String::strip).filter(t -> !t.isEmpty()).toList());
  }
}
