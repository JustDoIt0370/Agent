package dev.portfolio.opspilot.workflow;

import dev.portfolio.opspilot.lab.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/lab/drills")
public class LabRecipeController {

  public record Activate(@NotBlank @Size(max = 64) String expectedWindow, @NotNull RecipeParameters parameters) {}

  public record SaveRecipe(@NotBlank @Size(max = 80) String name, @NotNull RecipeParameters parameters) {}

  private final LabRecipeCatalog catalog;
  private final LabService lab;
  private final OpsService ops;

  public LabRecipeController(LabService lab, OpsService ops, LabRecipeCatalog catalog) {
    this.catalog = catalog;
    this.lab = lab;
    this.ops = ops;
  }

  @GetMapping("/recipes")
  public List<LabRecipeCatalog.Recipe> list() {
    return catalog.all();
  }

  @PostMapping("/recipes")
  public LabRecipeCatalog.Recipe save(@Valid @RequestBody SaveRecipe request) {
    return catalog.save(request.name(), request.parameters());
  }

  @PostMapping("/recipes/{id}/remove")
  public java.util.Map<String, Boolean> remove(@PathVariable String id) {
    catalog.remove(id);
    return java.util.Map.of("removed", true);
  }

  @GetMapping("/current")
  public RecipeWindow current() {
    return lab.recipeWindow();
  }

  @GetMapping("/windows/{id}/observations")
  public RecipeObservations observations(@PathVariable String id) {
    return lab.observeRecipe(id);
  }

  @PostMapping("/activate")
  public RecipeWindow activate(@Valid @RequestBody Activate request) {
    return ops.activateRecipe(request.expectedWindow(), request.parameters());
  }
}
