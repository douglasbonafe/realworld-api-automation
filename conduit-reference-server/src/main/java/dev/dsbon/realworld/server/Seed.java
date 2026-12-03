package dev.dsbon.realworld.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.dsbon.realworld.server.Store.Article;
import dev.dsbon.realworld.server.Store.User;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Loads {@code seed.json} into a store through the same operations the API uses. */
final class Seed {

  private Seed() {}

  static void load(Store store, ObjectMapper json) throws IOException {
    JsonNode seed;
    try (InputStream in = Seed.class.getResourceAsStream("/seed.json")) {
      if (in == null) {
        throw new IOException("seed.json is missing from the classpath");
      }
      seed = json.readTree(in);
    }

    Map<String, User> users = new HashMap<>();
    for (JsonNode u : seed.get("users")) {
      User user =
          store.createUser(u.get("username").asText(), u.get("email").asText(), u.get("password").asText());
      user.bio = textOrNull(u.get("bio"));
      user.image = textOrNull(u.get("image"));
      users.put(user.username, user);
    }
    for (JsonNode f : seed.get("follows")) {
      users.get(f.get("follower").asText()).following.add(users.get(f.get("followed").asText()).id);
    }
    Map<String, Article> articles = new HashMap<>();
    for (JsonNode a : seed.get("articles")) {
      List<String> tags = new ArrayList<>();
      a.get("tagList").forEach(t -> tags.add(t.asText()));
      Article article =
          store.createArticle(
              users.get(a.get("author").asText()),
              a.get("title").asText(),
              a.get("description").asText(),
              a.get("body").asText(),
              tags);
      articles.put(article.title, article);
    }
    for (JsonNode f : seed.get("favorites")) {
      articles.get(f.get("article").asText()).favoritedBy.add(users.get(f.get("user").asText()).id);
    }
    for (JsonNode c : seed.get("comments")) {
      store.addComment(
          articles.get(c.get("article").asText()),
          users.get(c.get("author").asText()),
          c.get("body").asText());
    }
  }

  private static String textOrNull(JsonNode node) {
    return node == null || node.isNull() ? null : node.asText();
  }
}
