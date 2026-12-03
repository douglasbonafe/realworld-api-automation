package dev.dsbon.realworld.restclient.tests;

import static org.assertj.core.api.Assertions.assertThat;

import dev.dsbon.realworld.restclient.ApiResponse;
import dev.dsbon.realworld.restclient.model.Dtos.Article;
import dev.dsbon.realworld.restclient.model.Dtos.ArticleResponse;
import dev.dsbon.realworld.restclient.model.Dtos.ArticlesResponse;
import dev.dsbon.realworld.restclient.model.Dtos.NewArticleRequest;
import dev.dsbon.realworld.restclient.model.Dtos.NewUserRequest;
import dev.dsbon.realworld.restclient.model.Dtos.ProfileResponse;
import dev.dsbon.realworld.restclient.model.Dtos.TagsResponse;
import dev.dsbon.realworld.restclient.model.Dtos.UpdateArticleRequest;
import dev.dsbon.realworld.restclient.support.BaseApiTest;
import dev.dsbon.realworld.restclient.support.BaseApiTest.AuthenticatedUser;
import dev.dsbon.realworld.restclient.support.TestData;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
 * <p>Each assertion message says what the sandbox does instead. Full write-up
 * in docs/contract-findings.md.
 */
@DisplayName("Known contract gaps")
class ContractGapsTest extends BaseApiTest {

  @Test
  @Tag("contract-gaps")
  @DisplayName("GET /articles/{slug} should be readable without a token")
  void articleShouldBeReadableAnonymously() {
    var user = registerFreshUser();
    String slug =
        user.session()
            .createArticle(
                NewArticleRequest.of(TestData.articleTitle(), "d", "b", TestData.tags()))
            .as(ArticleResponse.class)
            .article()
            .slug();

    ApiResponse response = anonymous.article(slug);

    assertThat(response.status())
        .as(
            "The RealWorld spec and this service's own OpenAPI document both list "
                + "GET /articles/{slug} as public (200/422, no 401 or 404). Observed: %s",
            response.describe())
        .isEqualTo(200);
  }

  @Test
  @Tag("contract-gaps")
  @DisplayName("GET /articles/{slug}/comments should be readable without a token")
  void commentsShouldBeReadableAnonymously() {
    var user = registerFreshUser();
    String slug =
        user.session()
            .createArticle(
                NewArticleRequest.of(TestData.articleTitle(), "d", "b", TestData.tags()))
            .as(ArticleResponse.class)
            .article()
            .slug();

    ApiResponse response = anonymous.comments(slug);

    assertThat(response.status())
        .as("Comments are a public read in the RealWorld spec. Observed: %s", response.describe())
        .isEqualTo(200);
  }

  @Test
  @Tag("contract-gaps")
  @DisplayName("registering a duplicate username should return 409")
  void duplicateUsernameShouldConflict() {
    var user = registerFreshUser();

    ApiResponse response =
        anonymous.register(
            NewUserRequest.of(user.username(), "other-" + user.email(), TestData.password()));

    assertThat(response.status())
        .as(
            "The OpenAPI document lists 409 for POST /users. This deployment accepts the "
                + "duplicate and returns 201, so usernames are not unique. Observed: %s",
            response.describe())
        .isEqualTo(409);
    assertThat(response.asError().errors()).containsKey("username");
  }

  @Test
  @Tag("contract-gaps")
  @DisplayName("?author= returns exactly that author's articles, newest first, paginated")
  void authorFilterShouldPageThroughTheAuthorsArticles() {
    var user = registerFreshUser();
    String older = createArticle(user, TestData.articleTitle());
    String newer = createArticle(user, TestData.articleTitle());

    var all = anonymous.listArticles(Map.of("author", user.username())).as(ArticlesResponse.class);
    assertThat(all.articles())
        .as("The author has two articles. On the sandbox ?author= returns an empty page.")
        .extracting(Article::slug)
        .containsExactly(newer, older);
    assertThat(all.articlesCount()).isEqualTo(2);

    var secondPage =
        anonymous
            .listArticles(Map.of("author", user.username(), "limit", "1", "offset", "1"))
            .as(ArticlesResponse.class);
    assertThat(secondPage.articles()).extracting(Article::slug).containsExactly(older);
    // The count describes the whole filtered set, not the page.
    assertThat(secondPage.articlesCount()).isEqualTo(2);
  }

  @Test
  @Tag("contract-gaps")
  @DisplayName("GET /tags lists a tag as soon as an article uses it")
  void tagsShouldIncludeTagsInUse() {
    var user = registerFreshUser();
    String tag = TestData.uniqueTag();
    user.session().createArticle(NewArticleRequest.of(TestData.articleTitle(), "d", "b", List.of(tag)));

    ApiResponse response = anonymous.tags();

    assertThat(response.status()).as(response.describe()).isEqualTo(200);
    assertThat(response.as(TagsResponse.class).tags())
        .as("The sandbox serves a fixed tag list that never includes tags of new articles.")
        .contains(tag);
  }

  @Test
  @Tag("contract-gaps")
  @Tag("multi-user")
  @DisplayName("following an author puts their new articles in the follower's feed")
  void followingShouldWork() {
    var author = registerFreshUser();
    var follower = registerFreshUser();

    ApiResponse response = follower.session().follow(author.username());

    assertThat(response.status())
        .as(
            "Following needs two identities alive at once. This sandbox keeps ONE global "
                + "session, so by the time the follower exists the author's profile is no "
                + "longer resolvable and the call 404s. Observed: %s",
            response.describe())
        .isEqualTo(200);
    assertThat(response.as(ProfileResponse.class).profile().following()).isTrue();

    String slug = createArticle(author, TestData.articleTitle());

    var feed = follower.session().feed(Map.of()).as(ArticlesResponse.class);
    assertThat(feed.articles()).extracting(Article::slug).containsExactly(slug);
    assertThat(feed.articles().getFirst().author().following()).isTrue();
  }

  @Test
  @Tag("contract-gaps")
  @Tag("multi-user")
  @DisplayName("a user cannot modify another user's article")
  void ownershipShouldBeEnforced() {
    var author = registerFreshUser();
    String slug = createArticle(author, TestData.articleTitle());

    var attacker = registerFreshUser();
    ApiResponse response =
        attacker.session().updateArticle(slug, UpdateArticleRequest.description("hijacked"));

    assertThat(response.status())
        .as(
            "A non-author editing an article should be rejected with 403. This cannot "
                + "be shown on the shared sandbox, where the single global session means the "
                + "'attacker' IS the current user. Observed: %s",
            response.describe())
        .isEqualTo(403);
    assertThat(response.asError().errors()).containsKey("article");

    // A 403 that still applied the change would be the worst of both worlds.
    assertThat(author.session().article(slug).as(ArticleResponse.class).article().description())
        .isEqualTo("d");
  }

  private String createArticle(AuthenticatedUser user, String title) {
    ApiResponse created =
        user.session().createArticle(NewArticleRequest.of(title, "d", "b", TestData.tags()));
    assertThat(created.status()).as(created.describe()).isEqualTo(201);
    return created.as(ArticleResponse.class).article().slug();
  }
}
