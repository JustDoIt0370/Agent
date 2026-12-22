package dev.portfolio.opspilot.workflow;

import dev.portfolio.opspilot.lab.RecipeParameters;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class LabRecipeCatalog {
  public record Recipe(String id, String name, RecipeParameters parameters, boolean builtIn) {}

  private static final List<Recipe> EXAMPLES = List.of(
    new Recipe("mixed-http", "慢查询与下游 503", new RecipeParameters(170, 0, 600, 30, 503), true),
    new Recipe("small-overhead", "低开销健康窗口", new RecipeParameters(35, 0, 600, 30, 200), true),
    new Recipe("pool-timeout", "连接池获取超时", new RecipeParameters(0, 4, 800, 0, 200), true)
  );
  private final DocumentStore store;

  public LabRecipeCatalog(DocumentStore store) {
    this.store = store;
  }

  public List<Recipe> all() {
    var recipes = new ArrayList<>(EXAMPLES);
    recipes.addAll(store.list("lab-recipe", Recipe.class));
    return List.copyOf(recipes);
  }

  public synchronized void remove(String id) {
    if (EXAMPLES.stream().anyMatch(r -> r.id().equals(id))) throw new IllegalArgumentException("内建示例只读");
    if (!store.deleteRecipe(id)) throw new NoSuchElementException("个人配方不存在");
  }

  public synchronized Recipe save(String name, RecipeParameters parameters) {
    String title = name.strip();
    var recipes = all();
    for (var entry : recipes) {
      if (entry.name().equals(title)) {
        if (!entry.builtIn() && entry.parameters().equals(parameters)) return entry;
        throw new IllegalStateException("已有同名配方，请换一个名称");
      }
    }
    if (recipes.size() - EXAMPLES.size() >= 100) throw new IllegalStateException("个人配方已满，请先移除不用的配方");
    var recipe = new Recipe(UUID.randomUUID().toString(), title, parameters, false);
    store.save("lab-recipe", recipe.id(), recipe);
    return recipe;
  }
}
