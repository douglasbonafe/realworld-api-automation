package dev.dsbon.realworld.restassured.tests;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;

import dev.dsbon.realworld.restassured.support.BaseApiTest;
import dev.dsbon.realworld.restassured.support.TestData;
import io.restassured.specification.ResponseSpecification;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Behaviour the RealWorld specification requires and the public sandbox at
 * api.realworld.show does not provide.
 *
 * <p>Tag {@code contract-gaps}: excluded against the sandbox (the parent pom's
 * default {@code test.excluded.groups}), run and required to pass with {@code
 * -Preference}, which CI uses against the local reference server. Tests also
 * tagged {@code multi-user} need two sessions alive at once, which the
 * sandbox's single global session makes impossible.
 *
 * <p>Full write-up in docs/contract-findings.md.
 */
@DisplayName("Known contract gaps")
class ContractGapsTest extends BaseApiTest {

  @Autowired ResponseSpecification okJson;

  @Test
  @Tag("contract-gaps")
  @DisplayName("GET /articles/{slug} should be readable without a token")
  void articleShouldBeReadableAnonymously() {
    var user = registerFreshUser();
    String slug = createArticle(user.token());

    given()
        .spec(anonymousSpec)
        .when()
        .get("/articles/{slug}", slug)
        .then()
        // The RealWorld spec and this service's own OpenAPI document both list
        // this operation as public (200/422, no 401 or 404). Observed: 404.
        .statusCode(200);
  }

  @Test
  @Tag("contract-gaps")
  @DisplayName("GET /articles/{slug}/comments should be readable without a token")
  void commentsShouldBeReadableAnonymously() {
    var user = registerFreshUser();
    String slug = createArticle(user.token());

    given()
        .spec(anonymousSpec)
        .when()
        .get("/articles/{slug}/comments", slug)
        .then()
        // Comments are a public read in the RealWorld spec. Observed: 404.
        .statusCode(200);
  }

  @Test
  @Tag("contract-gaps")
  @DisplayName("registering a duplicate username should return 409")
  void duplicateUsernameShouldConflict() {
    var user = registerFreshUser();

    given()
        .spec(anonymousSpec)
        .body(
            Map.of(
                "user",
                Map.of(
                    "username", user.username(),
                    "email", "other-" + user.email(),
                    "password", TestData.password())))
        .when()
        .post("/users")
        .then()
        // The OpenAPI document lists 409 for POST /users. This deployment
        // accepts the duplicate and returns 201 — usernames are not unique.
        .statusCode(409)
        .body("errors", hasKey("username"));
  }

  @Test
  @Tag("contract-gaps")
  @DisplayName("?author= returns exactly that author's articles, newest first, paginated")
  void authorFilterShouldPageThroughTheAuthorsArticles() {
    var user = registerFreshUser();
    String older = createArticle(user.token());
    String newer = createArticle(user.token());

    given()
        .spec(anonymousSpec)
        .queryParam("author", user.username())
        .when()
        .get("/articles")
        .then()
        .spec(okJson)
        // On the sandbox ?author= returns an empty page.
        .body("articles.slug", contains(newer, older))
        .body("articlesCount", equalTo(2));

    given()
        .spec(anonymousSpec)
        .queryParam("author", user.username())
        .queryParam("limit", 1)
        .queryParam("offset", 1)
        .when()
        .get("/articles")
        .then()
        .spec(okJson)
        .body("articles.slug", contains(older))
        // The count describes the whole filtered set, not the page.
        .body("articlesCount", equalTo(2));
  }

  @Test
  @Tag("contract-gaps")
  @DisplayName("GET /tags lists a tag as soon as an article uses it")
  void tagsShouldIncludeTagsInUse() {
    var user = registerFreshUser();
    String tag = TestData.uniqueTag();
    given()
        .spec(authenticated(user.token()))
        .body(
            Map.of(
                "article",
                Map.of("title", TestData.articleTitle(), "description", "d", "body", "b",
                    "tagList", List.of(tag))))
        .when()
        .post("/articles")
        .then()
        .statusCode(201);

    given()
        .spec(anonymousSpec)
        .when()
        .get("/tags")
        .then()
        .spec(okJson)
        // The sandbox serves a fixed tag list that never includes new tags.
        .body("tags", hasItem(tag));
  }

  @Test
  @Tag("contract-gaps")
  @Tag("multi-user")
  @DisplayName("following an author puts their new articles in the follower's feed")
  void followingShouldWork() {
    var author = registerFreshUser();
    var follower = registerFreshUser();

    given()
        .spec(authenticated(follower.token()))
        .when()
        .post("/profiles/{username}/follow", author.username())
        .then()
        // Following needs two identities alive at once. This sandbox keeps ONE
        // global session, so by the time the follower exists the author's
        // profile is no longer resolvable and the call 404s.
        .spec(okJson)
        .body("profile.following", equalTo(true));

    String slug = createArticle(author.token());

    given()
        .spec(authenticated(follower.token()))
        .when()
        .get("/articles/feed")
        .then()
        .spec(okJson)
        .body("articles.slug", contains(slug))
        .body("articles[0].author.following", equalTo(true));
  }

  @Test
  @Tag("contract-gaps")
  @Tag("multi-user")
  @DisplayName("a user cannot modify another user's article")
  void ownershipShouldBeEnforced() {
    var author = registerFreshUser();
    String slug = createArticle(author.token());
    var attacker = registerFreshUser();

    given()
        .spec(authenticated(attacker.token()))
        .body(Map.of("article", Map.of("description", "hijacked")))
        .when()
        .put("/articles/{slug}", slug)
        .then()
        // Cannot be shown on the shared sandbox, where the single global session
        // means the "attacker" IS the current user.
        .statusCode(403)
        .body("errors", hasKey("article"));

    // A 403 that still applied the change would be the worst of both worlds.
    given()
        .spec(authenticated(author.token()))
        .when()
        .get("/articles/{slug}", slug)
        .then()
        .spec(okJson)
        .body("article.description", equalTo("A description"));
  }

  private String createArticle(String token) {
    return given()
        .spec(authenticated(token))
        .body(TestData.newArticle(TestData.articleTitle()))
        .when()
        .post("/articles")
        .then()
        .statusCode(201)
        .extract()
        .path("article.slug");
  }
}
