# Contract-first: using the HTTP filters from an OpenAPI contract

This guide is for APIs that are written as an OpenAPI document first, with the controllers
implementing interfaces generated from it (OpenAPI Generator, for example). It shows how to describe
the `filter`, `orFilter` and `sort` parameters in the contract and turn the request parameters into
a `QueryPlan`.

<p align="center"><img src="assets/diagrams/contract-first.svg" alt="Contract-first flow: at build time the specrepo-filters.yaml fragment from the specification-repository-http jar is copied next to your OpenAPI contract, which references its parameters and its SpecrepoInvalidFilter 400 response, and OpenAPI Generator turns the contract into the ProductsApi interface; at run time ProductsController passes the servlet parameter map to ProductSearch, which preserves each value for HttpFilterParser.toQueryPlan (the parser stores the AllowedFieldsPolicy in the plan but checks no field) and then calls POLICY.validate(plan) itself; the plan goes to repository.query(plan) with a tenant server condition and is checked again when the query runs; a disallowed field is answered with a 400 Problem Details response" width="100%"></p>

Read [security.md](security.md) first: the field allow-list is still mandatory here.

## 1. Contract-first or code-first

| | Code-first | Contract-first |
|---|---|---|
| Source of truth | the controller (`@FilterableQuery`) | the OpenAPI document |
| Parameters bound by | `QueryPlanArgumentResolver` | your controller reads the servlet parameter map |
| Allow-list declared in | the annotation | your code, mirrored in the contract |
| OpenAPI document | generated from the code; springdoc does not describe the `@FilterableQuery` parameters yet (planned in [#133](https://github.com/borja-glez/spring-boot-specification-repository/issues/133)) | written by you |

Choose code-first when the Java code is the source of truth. Choose contract-first when the contract
is reviewed, published or shared before the code exists, or when other teams generate clients from
it. In contract-first the annotation and its argument resolver are not involved: you call
`HttpFilterParser` yourself.

## 2. Referencing the fragment

The `specification-repository-http` jar ships a reusable fragment,
`META-INF/specrepo/openapi/specrepo-filters.yaml`, with the parameters `SpecrepoFilter`,
`SpecrepoOrFilter` and `SpecrepoSort`, the schemas `SpecrepoFilterOperator` and
`SpecrepoInvalidFilterProblem`, and the response `SpecrepoInvalidFilter`. Copy it next to your
contract so that tooling can resolve the `$ref`. With Gradle:

```kotlin
val specrepoOpenApi by configurations.creating
dependencies {
    specrepoOpenApi("com.borjaglez.specrepository:specification-repository-http:<version>") { isTransitive = false }
}

val extractSpecrepoFragment by tasks.registering(Copy::class) {
    from(zipTree(specrepoOpenApi.singleFile)) { include("META-INF/specrepo/openapi/specrepo-filters.yaml") }
    into(layout.projectDirectory.dir("src/main/openapi"))
    eachFile { path = name }
    includeEmptyDirs = false
}
```

`<version>` is the library version you use. Keep your contract in `src/main/openapi` too, so that
`./specrepo-filters.yaml` resolves next to it, and make the generator task depend on
`extractSpecrepoFragment` so the file exists when the contract is resolved. The copy is a build
output: add `src/main/openapi/specrepo-filters.yaml` to `.gitignore`.

The target is not `src/main/resources` on purpose: that folder is an input of `processResources`,
and Gradle fails the build when `processResources` uses an output of `extractSpecrepoFragment`
without depending on it. If the contract must live in the resources, add
`tasks.processResources { dependsOn(extractSpecrepoFragment) }`.

Then reference the components from an endpoint:

```yaml
paths:
  /products:
    get:
      operationId: searchProducts
      x-specrepo-filterable-fields: [name, status, category.name]
      x-specrepo-sortable-fields: [name, createdAt]
      parameters:
        - $ref: './specrepo-filters.yaml#/components/parameters/SpecrepoFilter'
        - $ref: './specrepo-filters.yaml#/components/parameters/SpecrepoOrFilter'
        - $ref: './specrepo-filters.yaml#/components/parameters/SpecrepoSort'
      responses:
        '200':
          description: The matching products.
        '400':
          $ref: './specrepo-filters.yaml#/components/responses/SpecrepoInvalidFilter'
```

`filter` conditions are combined with AND. The conditions of one `orFilter` group, separated by
`;`, are combined with OR, and each group is ANDed with the `filter` conditions and with the other
groups: `filter=name:contains:john&orFilter=status:eq:ACTIVE;category.name:eq:Books` means
`name contains john AND (status = ACTIVE OR category.name = Books)`.

The parameter names and the separators in the fragment (`|` between the values of `in`, `notin`
and `between`, `;` between the conditions of an `orFilter` group) are the defaults of
`HttpFilterParserConfiguration`. If you change them with `specrepository.http.*` (`filter-param`,
`or-filter-param`, `sort-param`, `multi-value-separator`, `or-group-separator`), change the
parameter names, descriptions and patterns in the contract as well.

## 3. Declaring the allow-list in the contract

The generic `field:operator:value` syntax accepts any field, so narrow it per endpoint. Two ways,
which you can combine:

- Give the items a `pattern` that lists the fields that endpoint allows. Define the parameters
  inline (or in your own components) instead of referencing `SpecrepoFilter` and `SpecrepoSort`
  as is:

  ```yaml
  - name: filter
    in: query
    style: form
    explode: true
    schema:
      type: array
      items:
        type: string
        pattern: '^(name|status|category\.name):[A-Za-z][A-Za-z0-9_]*(:.*)?$'
  - name: sort
    in: query
    style: form
    explode: true
    schema:
      type: array
      items:
        type: string
        pattern: '^(name|createdAt)(,(asc|desc))?$'
  ```

  Narrow `orFilter` the same way, repeating the condition after `;` as the pattern of
  `SpecrepoOrFilter` does.

- Declare `x-specrepo-filterable-fields` and `x-specrepo-sortable-fields` on the operation, as in
  the example above: the first mirrors the filterable fields of the policy (the first argument of
  `AllowedFieldsPolicy.of`), the second its sortable fields. They are documentation for contract
  tooling (linters, generated docs); the library does not read them.

Neither is a security control. A client can ignore the contract, so the server must enforce the
list itself, which is what the next section does. Review the contract and the Java list together so
they do not drift.

## 4. The controller

Keep the generated `List<String>` arguments in the controller signature. When a parameter occurs
once, Spring MVC splits its value at commas while binding the list. For example, `sort=name,desc`
becomes `["name", "desc"]` and `filter=name:contains:sal, aceite` becomes
`["name:contains:sal", "aceite"]`. Repeated parameters can hide the problem because Spring
receives their separate values as an array.

Inject `jakarta.servlet.http.HttpServletRequest` into the controller. Spring supplies the current
request, and `getParameterMap()` gives you one decoded string per occurrence, with commas intact.
An absent parameter has no entry. Copy each array to a list under its original name so the parser
can look up the names configured by `specrepository.http.*`.

```java
@Component
class ProductSearch {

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
```

`ContractFirstGuideExampleTest` runs this code through Spring MVC with MockMvc.

The fourth argument of `toQueryPlan`, `Set.of("name")`, lists the fields matched
case-insensitively, like `caseInsensitiveFields` of `@FilterableQuery`. On `name`, the `eq`, `neq`,
`contains`, `notcontains`, `startswith` and `endswith` conditions compare `unaccent(upper(name))`
with the value normalized the same way, so they are accent-insensitive too and, on PostgreSQL,
need the `unaccent` extension (see [Case-insensitive fields](../README.md#case-insensitive-fields)).
A plain index on `name` does not serve that expression. Pass `Set.of()` to keep the default,
case-sensitive matching.

`HttpFilterParser` is an auto-configured bean (`HttpFilterAutoConfiguration`, active in a servlet web
application) built from the `specrepository.http.*` properties, so inject it rather than calling
`new HttpFilterParser()`: that way the operator, size and length limits you configured apply.

The parser does not check the fields. `toQueryPlan` stores the policy in the plan, and the plan is
checked again when the query runs, but calling `AllowedFieldsPolicy#validate(plan)` right away, as
`toPlan` does, fails before any work is done. A field outside the lists throws
`DisallowedFieldException`; a malformed filter throws `HttpFilterSyntaxException` or
`HttpUnknownOperatorException`.

Server conditions (ownership, tenant, soft delete) are never client input. Add them to the plan with
`repository.query(plan).where(...)`; the policy does not apply to them:

```java
@RestController
class ProductsController implements ProductsApi {

  private final ProductSearch search;
  private final ProductRepository repository; // extends SpecificationRepository<Product, Long>
  private final HttpServletRequest request;

  ProductsController(
      ProductSearch search, ProductRepository repository, HttpServletRequest request) {
    this.search = search;
    this.repository = repository;
    this.request = request;
  }

  @Override
  public ResponseEntity<List<ProductDto>> searchProducts(
      List<String> filter, List<String> orFilter, List<String> sort) {
    QueryPlan<Product> plan = search.toPlan(request.getParameterMap());
    List<Product> products =
        repository.query(plan).where("tenantId", Operators.EQUALS, currentTenantId()).findAll();
    return ResponseEntity.ok(products.stream().map(ProductDto::from).toList());
  }
}
```

Supply your own `ProductsApi`, `ProductRepository`, `ProductDto` and `currentTenantId()`. Keep the
tenant field out of the allow-list. The test models the generated interface and checks the plan
at the point where this controller calls the repository.

Pagination works as in the code-first case: add the paging parameters to the contract and pass a
`Pageable` to `findAll(Pageable)` or `findSlice(Pageable)`. A sort in the `Pageable` is validated
against the sortable fields of the plan (see [security.md](security.md)).

## 5. Errors

`HttpFilterProblemDetailsExceptionHandler` is registered by default (unless
`specrepository.http.problem-details.enabled=false`). It is a `@RestControllerAdvice`, so it answers
the client errors with `400` and a `ProblemDetail` whoever called the parser: a generated
interface's controller behaves like one with `@FilterableQuery`. Spring MVC also matches the cause
of an exception, so a library exception that surfaces wrapped from deeper layers, for example while
the query runs (a repository proxy wraps it in `InvalidDataAccessApiUsageException`), is still a
`400`. The body is what `SpecrepoInvalidFilterProblem` describes, with a `field` property when the
error names a field. See [HTTP status of each exception](security.md#http-status-of-each-exception).

## 6. Hexagonal architectures

In the REST adapter, read each configured name with `request.getParameterValues(name)`. Copy the
values into a record with three lists, keeping `null` for an absent parameter. The persistence
adapter can then build the map with the configured names, omit absent entries and call
`HttpFilterParser` and the repository. The allow-list stays next to the entity fields, and the
domain stays independent of the servlet API and the library.

## 7. Limitations

- With method validation active, a generated `@Pattern` on each list item checks the values Spring
  bound. It can reject a fragment such as `desc` before the controller runs. Rely on item patterns
  only when the binding preserves whole values. Reading the request inside the method cannot undo
  an earlier validation failure.
- The default separator for `between`, `in` and `notin` is `|`. For example, `name:between:10,20`
  is invalid. Use `name:between:10|20` for two bounds.
- The separators have no escape character: a value of `in`, `notin` or `between` cannot contain
  `|`, and a value inside `orFilter` cannot contain `;`.
- An empty value cannot be expressed.
- Contract patterns validate the syntax only; they do not know which operators suit which type.
