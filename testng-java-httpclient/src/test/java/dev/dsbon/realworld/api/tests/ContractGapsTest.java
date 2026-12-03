package dev.dsbon.realworld.api.tests;

import static org.assertj.core.api.Assertions.assertThat;

import dev.dsbon.realworld.api.client.ApiResponse;
import dev.dsbon.realworld.api.model.Dtos.ArticleResponse;
import dev.dsbon.realworld.api.model.Dtos.ArticlesResponse;
import dev.dsbon.realworld.api.model.Dtos.NewArticleRequest;
import dev.dsbon.realworld.api.model.Dtos.NewUserRequest;
import dev.dsbon.realworld.api.model.Dtos.ProfileResponse;
import dev.dsbon.realworld.api.model.Dtos.TagsResponse;
import dev.dsbon.realworld.api.model.Dtos.UpdateArticleRequest;
import dev.dsbon.realworld.api.support.BaseApiTest;
import dev.dsbon.realworld.api.support.BaseApiTest.AuthenticatedUser;
import dev.dsbon.realworld.api.support.TestData;
import java.util.List;
import java.util.Map;
import org.testng.annotations.Test;

/**
 * Behaviour the RealWorld specification requires and the public sandbox at
 * api.realworld.show does not provide.
 *
 * <p>Group {@code contract-gaps}: excluded from {@code testng.xml}, the suite
 * used against the sandbox, because they fail there for reasons outside this
 * repository. They run, and must pass, in {@code testng-reference.xml}, which
 * CI uses against the local reference server. Tests also tagged {@code
 * multi-user} need two sessions alive at once, which the sandbox's single
 * global session makes impossible.
 *
 * <p>Each assertion message says what the sandbox does instead, so a failure
 * there reads as a finding rather than a mystery. Full write-up in
 * docs/contract-findings.md.
 */
public class ContractGapsTest extends BaseApiTest {

  @Test(
      groups = "contract-gaps",
      description = "GET /articles/{slug} is documented as public but 404s without a token")
  public void articleShouldBeReadableAnonymously() {
    var user = registerFreshUser();
    String slug =
        user.client()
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

  @Test(
      groups = "contract-gaps",
      description = "GET /articles/{slug}/comments is documented as public but 404s without a token")
  public void commentsShouldBeReadableAnonymously() {
    var user = registerFreshUser();
    String slug =
        user.client()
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

  @Test(
      groups = "contract-gaps",
      description = "Registering a duplicate username should return 409, not 201")
  public void duplicateUsernameShouldConflict() {
    var user = registerFreshUser();

    ApiResponse response =
        anonymous.register(
            NewUserRequest.of(
                user.username(), "other-" + user.email(), TestData.password()));

    assertThat(response.status())
        .as(
            "The OpenAPI document lists 409 for POST /users. This deployment accepts the "
                + "duplicate and returns 201, so usernames are not unique. Observed: %s",
            response.describe())
        .isEqualTo(409);
    assertThat(response.asError().errors()).containsKey("username");
  }

  @Test(
      groups = "contract-gaps",
      description = "?author= returns exactly that author's articles, newest first, paginated")
  public void authorFilterShouldPageThroughTheAuthorsArticles() {
    var user = registerFreshUser();
    String older = createArticle(user, TestData.articleTitle());
    String newer = createArticle(user, TestData.articleTitle());

    var all = anonymous.listArticles(Map.of("author", user.username())).as(ArticlesResponse.class);
    assertThat(all.articles())
        .as("The author has two articles. On the sandbox ?author= returns an empty page.")
        .extracting(a -> a.slug())
        .containsExactly(newer, older);
    assertThat(all.articlesCount()).isEqualTo(2);

    var secondPage =
        anonymous
            .listArticles(Map.of("author", user.username(), "limit", "1", "offset", "1"))
            .as(ArticlesResponse.class);
    assertThat(secondPage.articles()).extracting(a -> a.slug()).containsExactly(older);
    // The count describes the whole filtered set, not the page.
    assertThat(secondPage.articlesCount()).isEqualTo(2);
  }

  @Test(
      groups = "contract-gaps",
      description = "GET /tags lists a tag as soon as an article uses it")
  public void tagsShouldIncludeTagsInUse() {
    var user = registerFreshUser();
    String tag = TestData.uniqueTag();
    user.client().createArticle(NewArticleRequest.of(TestData.articleTitle(), "d", "b", List.of(tag)));

    ApiResponse response = anonymous.tags();

    assertThat(response.status()).as(response.describe()).isEqualTo(200);
    assertThat(response.as(TagsResponse.class).tags())
        .as("The sandbox serves a fixed tag list that never includes tags of new articles.")
        .contains(tag);
  }

  @Test(
      groups = {"contract-gaps", "multi-user"},
      description = "Following an author puts their new articles in the follower's feed")
  public void followingShouldWork() {
    var author = registerFreshUser();
    var follower = registerFreshUser();

    ApiResponse response = follower.client().follow(author.username());

    assertThat(response.status())
        .as(
            "Following needs two identities to exist at once. This sandbox keeps ONE "
                + "global session, so by the time the follower is registered the author's "
                + "profile is no longer resolvable and the call 404s. Observed: %s",
            response.describe())
        .isEqualTo(200);
    assertThat(response.as(ProfileResponse.class).profile().following()).isTrue();

    String slug = createArticle(author, TestData.articleTitle());

    var feed = follower.client().feed(Map.of()).as(ArticlesResponse.class);
    assertThat(feed.articles()).extracting(a -> a.slug()).containsExactly(slug);
    assertThat(feed.articles().getFirst().author().following()).isTrue();
  }

  @Test(
      groups = {"contract-gaps", "multi-user"},
      description = "A user cannot modify another user's article")
  public void ownershipShouldBeEnforced() {
    var author = registerFreshUser();
    String slug = createArticle(author, TestData.articleTitle());

    var attacker = registerFreshUser();
    ApiResponse response =
        attacker.client().updateArticle(slug, UpdateArticleRequest.description("hijacked"));

    assertThat(response.status())
        .as(
            "A non-author editing an article should be rejected with 403. This cannot "
                + "be shown on the shared sandbox, where the single global session means the "
                + "'attacker' IS the current user. Observed: %s",
            response.describe())
        .isEqualTo(403);
    assertThat(response.asError().errors()).containsKey("article");

    // A 403 that still applied the change would be the worst of both worlds.
    assertThat(author.client().article(slug).as(ArticleResponse.class).article().description())
        .isEqualTo("d");
  }

  private String createArticle(AuthenticatedUser user, String title) {
    ApiResponse created =
        user.client().createArticle(NewArticleRequest.of(title, "d", "b", TestData.tags()));
    assertThat(created.status()).as(created.describe()).isEqualTo(201);
    return created.as(ArticleResponse.class).article().slug();
  }
}
