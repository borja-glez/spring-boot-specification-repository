package com.borjaglez.specrepository.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.data.domain.Sort;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.borjaglez.specrepository.core.AllowedFieldsPolicy;
import com.borjaglez.specrepository.core.DisallowedFieldException;
import com.borjaglez.specrepository.core.GroupCondition;
import com.borjaglez.specrepository.core.LogicalOperator;
import com.borjaglez.specrepository.core.Operators;
import com.borjaglez.specrepository.core.PredicateCondition;
import com.borjaglez.specrepository.core.QueryPlan;

/**
 * Compiles and exercises the Java code of docs/contract-first.md. The body of {@code ProductSearch}
 * between the snippet markers is the one in the guide, where the class is a top-level
 * {@code @Component} instead of a static nested class.
 */
@WebMvcTest(ContractFirstGuideExampleTest.ProductsController.class)
@ContextConfiguration(
    classes = {
      ContractFirstGuideExampleTest.ProductsController.class,
      ContractFirstGuideExampleTest.ProductSearch.class
    })
class ContractFirstGuideExampleTest {

  @Autowired private MockMvc mvc;

  static class Product {}

  // --- begin snippet: docs/contract-first.md ---
  static class ProductSearch {

    private static final AllowedFieldsPolicy POLICY =
        AllowedFieldsPolicy.of(
            Set.of("name", "status", "category.name"), Set.of("name", "createdAt"));

    private final HttpFilterParser parser;

    ProductSearch(HttpFilterParser parser) {
      this.parser = parser;
    }

    QueryPlan<Product> toPlan(Map<String, String[]> parameters) {
      Map<String, List<String>> params = new LinkedHashMap<>();
      parameters.forEach((name, values) -> params.put(name, List.of(values)));
      QueryPlan<Product> plan = parser.toQueryPlan(Product.class, params, POLICY, Set.of("name"));
      // The parser does not check the fields: fail now, with a 400, instead of when the query runs.
      POLICY.validate(plan);
      return plan;
    }
  }

  // --- end snippet ---

  // Stand in for the generated interface so Spring MVC performs the same list binding.
  interface ProductsApi {
    @GetMapping("/products")
    void searchProducts(
        @RequestParam(name = "filter", required = false) List<String> filter,
        @RequestParam(name = "orFilter", required = false) List<String> orFilter,
        @RequestParam(name = "sort", required = false) List<String> sort);
  }

  @RestController
  static class ProductsController implements ProductsApi {
    private final ProductSearch search;
    private final HttpServletRequest request;

    ProductsController(ProductSearch search, HttpServletRequest request) {
      this.search = search;
      this.request = request;
    }

    @Override
    public void searchProducts(List<String> filter, List<String> orFilter, List<String> sort) {
      QueryPlan<Product> plan = search.toPlan(request.getParameterMap());
      // Inspect the plan the guide would hand to the repository.
      request.setAttribute("plan", plan);
    }
  }

  private QueryPlan<?> planFor(MockHttpServletRequestBuilder request) throws Exception {
    return (QueryPlan<?>)
        mvc.perform(request)
            .andExpect(status().isOk())
            .andReturn()
            .getRequest()
            .getAttribute("plan");
  }

  @Test
  void shouldKeepTheDirectionOfASingleSort() throws Exception {
    QueryPlan<?> plan = planFor(get("/products").queryParam("sort", "name,desc"));

    assertThat(plan.sort()).isEqualTo(Sort.by(Sort.Order.desc("name")));
  }

  @Test
  void shouldKeepACommaInASingleFilterValue() throws Exception {
    QueryPlan<?> plan = planFor(get("/products").queryParam("filter", "name:contains:sal, aceite"));

    assertThat(plan.rootCondition().conditions())
        .containsExactly(
            new PredicateCondition("name", Operators.CONTAINS, "sal, aceite", true, false));
  }

  @Test
  void shouldKeepCommasInsideInValuesAndPreserveRepeatedSortOrder() throws Exception {
    QueryPlan<?> plan =
        planFor(
            get("/products")
                .queryParam("filter", "name:in:sal, fina|sal, gruesa")
                .queryParam("sort", "name,desc", "createdAt,asc"));

    assertThat(plan.rootCondition().conditions())
        .containsExactly(
            new PredicateCondition(
                "name", Operators.IN, List.of("sal, fina", "sal, gruesa"), false, false));
    assertThat(plan.sort())
        .isEqualTo(Sort.by(Sort.Order.desc("name"), Sort.Order.asc("createdAt")));
  }

  @Test
  void shouldRejectACommaAsTheBetweenSeparator() throws Exception {
    mvc.perform(get("/products").queryParam("filter", "name:between:10,20"))
        .andExpect(status().isBadRequest())
        .andExpect(
            result ->
                assertThat(result.getResolvedException())
                    .isInstanceOf(HttpFilterSyntaxException.class)
                    .hasMessageContaining("requires exactly 2 non-empty values"));
  }

  @Test
  void shouldBuildAPlanWithFilterOrGroupAndSort() throws Exception {
    QueryPlan<?> plan =
        planFor(
            get("/products")
                .queryParam("filter", "name:contains:john")
                .queryParam("orFilter", "status:eq:ACTIVE;category.name:eq:Books, Music")
                .queryParam("sort", "createdAt,desc"));

    assertThat(plan.entityType()).isEqualTo(Product.class);
    assertThat(plan.rootCondition().logicalOperator()).isEqualTo(LogicalOperator.AND);
    assertThat(plan.rootCondition().conditions())
        .containsExactly(
            new PredicateCondition("name", Operators.CONTAINS, "john", true, false),
            new GroupCondition(
                LogicalOperator.OR,
                List.of(
                    new PredicateCondition("status", Operators.EQUALS, "ACTIVE", false, false),
                    new PredicateCondition(
                        "category.name", Operators.EQUALS, "Books, Music", false, false))));
    assertThat(plan.sort()).isEqualTo(Sort.by(Sort.Order.desc("createdAt")));
  }

  @Test
  void shouldToleratePartiallyAbsentParameters() throws Exception {
    QueryPlan<?> plan = planFor(get("/products").queryParam("filter", "status:eq:ACTIVE"));

    assertThat(plan.rootCondition().conditions()).hasSize(1);
    assertThat(plan.sort().isUnsorted()).isTrue();
  }

  @Test
  void shouldToleratePlainAbsentParameters() throws Exception {
    QueryPlan<?> plan = planFor(get("/products"));

    assertThat(plan.rootCondition().conditions()).isEmpty();
    assertThat(plan.sort().isUnsorted()).isTrue();
  }

  @Test
  void shouldRejectAFilterOnAFieldOutsideTheAllowList() throws Exception {
    mvc.perform(get("/products").queryParam("filter", "passwordHash:eq:x"))
        .andExpect(status().isBadRequest())
        .andExpect(
            result ->
                assertThat(result.getResolvedException())
                    .isInstanceOf(DisallowedFieldException.class));
  }

  @Test
  void shouldRejectASortOnAFieldOutsideTheAllowList() throws Exception {
    mvc.perform(get("/products").queryParam("sort", "status,asc"))
        .andExpect(status().isBadRequest())
        .andExpect(
            result ->
                assertThat(result.getResolvedException())
                    .isInstanceOf(DisallowedFieldException.class));
  }
}
