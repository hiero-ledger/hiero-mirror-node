# Working with Spring Data JDBC after the JPA removal

Once [PR 13481](https://github.com/hiero-ledger/hiero-mirror-node/pull/13481) merges, every Java module that uses the database (common, graphql, grpc, importer, rest-java, web3) uses Spring Data JDBC instead of Spring Data JPA. Hibernate, `jakarta.persistence` and hypersistence-utils are gone. The sections below list what to write differently and what to check in reviews.

## Entities

Map entities with Spring Data annotations (`org.springframework.data.annotation` and `org.springframework.data.relational.core.mapping`). Column names still derive from field names in snake_case.

| On main (JPA)                                     | Now (Spring Data JDBC)                                                                                                                                                                                                                                                 |
| ------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `@Entity` and `@MappedSuperclass`                 | `@Table` on the concrete class only; a superclass needs no annotation                                                                                                                                                                                                  |
| `@Id`, `@Transient`, `@Column(name = "x")`        | Same names from Spring Data: `@Id`, `@Transient`, `@Column("x")`                                                                                                                                                                                                       |
| `@Column(updatable = false)`                      | `@InsertOnlyProperty`                                                                                                                                                                                                                                                  |
| `@EmbeddedId`                                     | `@Id @Embedded(onEmpty = USE_NULL)` on the id field, as in `AccountBalance`                                                                                                                                                                                            |
| `@IdClass` with several `@Id` fields              | The fields become `@Transient`, a `getId()` with `@Id @Embedded.Nullable @AccessType(PROPERTY)` builds the id from them, and an explicit `setId(Id)` copies it back into the fields, since Spring Data sets the id through it when reading. See `AbstractTokenAccount` |
| `@Convert(converter = EntityIdConverter.class)`   | Nothing: `EntityId` converts to and from `long` globally                                                                                                                                                                                                               |
| `@Enumerated(ORDINAL)`                            | Add the enum to `OrdinalEnums.TYPES` (see Column types)                                                                                                                                                                                                                |
| `@Enumerated(STRING)` on a PostgreSQL enum column | Nothing: enums are written by name                                                                                                                                                                                                                                     |
| `@JdbcTypeCode(SqlTypes.JSON)`                    | A JSONB converter entry, and a `ListHolder` for lists (see Column types)                                                                                                                                                                                               |
| `@OneToMany`                                      | `@MappedCollection(idColumn = "...")`, only for children owned by the parent                                                                                                                                                                                           |

- Don't model references between tables as object fields. Store the other row's id (`long` or `EntityId`) and load it through its own repository: there's no lazy loading and no `@ManyToOne`.
- A `@MappedCollection` loads with its parent every time. Saving a parent that already exists deletes its children and inserts them again.
- A `List` of simple values (such as `List<Short>`) maps to a PostgreSQL array. A `List` of objects maps to a child table, so a JSONB list needs a `ListHolder`.
- `@UpsertColumn` and `@Upsertable` work as before. The importer now builds upsert SQL from the Spring Data mapping, so a `@Transient` field is not a column unless it is part of the id.

## Repositories and queries

Every `@Query` is plain SQL that Spring Data JDBC runs as written. Use `@Query` and `@Modifying` from `org.springframework.data.jdbc.repository.query`.

- Write `@Query("select ...")`, without `value =` or `nativeQuery = true`. JPQL doesn't exist anymore: use table and column names, never entity or field names.
- Bind only named parameters (`:consensusTimestamp`), matching a method parameter name or its `@Param`. Positional `?1` parameters aren't supported.
- Don't page or sort a `@Query` through Spring Data. A `Page`, `Slice` or `Limit` return or parameter fails at startup, and a `Pageable` or `Sort` parameter is silently ignored. Write `order by` and `limit :limit` in the SQL and pass the values as parameters.
- Derived queries (`findByXxx`) still work for mapped columns, including `Pageable` and embedded id properties (`findByIdConsensusTimestamp`). They can't filter on a `@Transient` field, so for an entity whose id is built from `@Transient` fields, write a `@Query`.
- An aggregate query without `group by` that returns an entity, such as `select max(...) ...`, returns one row of nulls when nothing matches. That maps to an entity with null fields instead of an empty result: add `having count(*) > 0`.
- A `@Modifying` query called outside a transaction commits on its own. Make the method or its caller `@Transactional` when it must share a transaction, for example with `set local`.
- Extend `CrudRepository` only when the `@Id` is unique per row. Otherwise extend `Repository` and declare the queries you need: every `address_book_entry` row of one book shares its `consensus_timestamp`, so `findById` and `save` can't work there.
- Each application enables repositories with `@EnableJdbcRepositories(repositoryBaseClass = MergingJdbcRepository.class)`. A new application module must do the same, or `save()` behaves differently (see Saving data).

## Query result types

Return an entity, a record, a Lombok `@Value` class or a single scalar column. Spring Data maps each result column to the field with the same name in snake_case.

- Alias computed columns in snake_case: `as node_account_id` maps to `nodeAccountId`. PostgreSQL lower-cases unquoted aliases, so `as nodeAccountId` arrives as `nodeaccountid` and maps to nothing.
- Don't return an interface projection from a `@Query`: Spring Data JDBC can't map one. Use a record or `@Value` class instead, as `NetworkNodeDto`, `ContractTransactionHashLookup` and `TokenAccountAssociationsCount` do.
- Don't use `rowMapperClass`. Spring Data registers no native-image hint for the mapper class, and no repository uses one now: aliases plus a record cover every case so far.
- A single scalar such as `Optional<Long>`, `long` or `List<Long>` works. A single `bytea` column doesn't: Spring Data reads `byte[]` and `Optional<byte[]>` as a collection of bytes and fails with "Bad value for type byte". Read it into a one-field wrapper, as `ContractRuntimeBytecode` and `ContractStateValue` do in web3.
- Return types need no reflection hint for native images: Spring Data AOT registers them.

## Saving data

A loaded entity is a plain object: changing it writes nothing until you call `save()`, `insert()` or `update()`.

- There's no persistence context. Changing a loaded entity inside a transaction doesn't update the row, and there's no `flush()` or `EntityManager`.
- There's no first-level cache. Two `findById` calls for the same id run two queries.
- `save()` comes from `MergingJdbcRepository` and keeps JPA's behavior. It inserts when `Persistable.isNew()` returns true or the id is null. Otherwise it runs `existsById`, then updates the row if it exists and inserts it if not.
- When the caller knows whether the row exists, call `insert()` or `update()` instead. Both run a single statement without the `existsById` read. They come from `InsertUpdateRepository`, which `MergingJdbcRepository` implements, so a repository only has to extend that interface. `update()` of a missing row does nothing and raises no error, because Spring Data JDBC doesn't check the update count of an entity without `@Version`. Only use it for a row known to exist, and keep `save()` where the row can be deleted meanwhile, as `BalanceReconciliationService` does for a running job that retention can prune.
- `saveAll()` expects a list of one entity class. If the first entity is new, which is always the case for the `Persistable` entities, it inserts the whole list with one batched `insertAll()` and no read. Otherwise it merges each entity like `save()`, with one `existsById` per row.
- That per-row `existsById` makes `save()`, and `saveAll()` of entities that aren't `Persistable`, a poor fit for bulk writes. Importer ingestion keeps using its batch persisters and `@Upsertable` upserts, unchanged.
- Ids are always inserted as given, including 0: no mirror node table generates ids. `AssignedIdDataAccessStrategy` handles this, and also keeps embedded id columns out of `UPDATE ... SET`, which Citus rejects for distribution columns. Don't remove it, and test persistence changes against the v2 (Citus) profile too.
- `@InsertOnlyProperty` columns are written on insert and never updated.

## Column types

Most column types need nothing, but a new ordinal enum or JSONB column needs a converter entry, or the write fails. Converters live in `common/.../converter` and are registered in `CommonConfiguration.userConverters()`.

| Java type                         | Column                  | What to add                                                                           |
| --------------------------------- | ----------------------- | ------------------------------------------------------------------------------------- |
| Enum stored as its ordinal        | `smallint` or `integer` | The enum and its `values()` in `OrdinalEnums.TYPES`                                   |
| Any other enum                    | PostgreSQL enum         | Nothing: `NativeEnumJdbcConverter` binds the name                                     |
| An object                         | `jsonb`                 | A `READERS` entry in `JsonbTypes`                                                     |
| A list of objects                 | `jsonb`                 | A `ListHolder` record and a `READERS` entry (below)                                   |
| `Range<Long>`                     | `int8range`             | Nothing                                                                               |
| `EntityId`                        | `bigint`                | Nothing                                                                               |
| `byte[][]` query method parameter | `bytea[]`               | Nothing                                                                               |
| `byte[][]` entity field           | `bytea[]`               | A holder record, as `Transaction` stores `max_custom_fees` in a `MaxCustomFeesHolder` |
| A list of simple values           | Array                   | Nothing                                                                               |

To add a JSONB list column, follow `AbstractRegisteredNode.serviceEndpoints`:

1. Add `record FooListHolder(List<Foo> items) implements ListHolder<Foo>` with a static `of(list)` that returns null for null.
2. Store the holder in the entity: `@Column("foo") private FooListHolder fooColumn;`.
3. Expose `List<Foo>` through a getter, a setter and a builder method that wrap and unwrap the holder, so callers don't change.
4. Add `FooListHolder` to `JsonbTypes.READERS` with a `TypeReference<List<Foo>>`.

## Native image and AOT

Run `./gradlew :<module>:compileAotJava` for every native module you touch before pushing. Spring Data AOT generates each repository's implementation at build time, and some query and return-type mistakes fail only there, not in tests.

- The native modules are grpc, importer, monitor, rest-java and web3. `processAot` only generates the sources; CI fails at `compileAotJava`.
- Rerun it after changing a repository, a `@Query`, an entity, or a converter.
- Keep `-Dspring.aot.data.accessors.enabled=false` in `spring-conventions.gradle.kts`. Spring Data's generated property accessors slow down importer ingestion in the native image.
- A type you deserialize with Jackson yourself needs a reflection hint in the module's `RuntimeHintsConfiguration`, as grpc registers `NetworkServiceImpl.ServiceEndpointRow`. Repository return types need none.

## Tests

Tests keep using `DomainBuilder`; only the JPA test helpers are gone.

- `domainBuilder.xxx().persist()` now inserts through `JdbcAggregateTemplate.insert()`. Like `EntityManager.persist()` before, it always runs an INSERT, so it never updates an existing row. A second `persist()` of the same id fails on tables with a primary key.
- There's no `EntityManager`, `TestEntityManager` or `@DataJpaTest`, and nothing to flush or clear. Assert through a repository or `JdbcTemplate`.
- For a new entity with a composite id, add it to `CompositeIdMappingTest` (common) and `CompositeIdPersistenceTest` (importer). They check that its id columns are written and read back correctly.
- The acceptance test module (`test`) has no datasource, so it excludes `spring-boot-starter-data-jdbc`. Keep that exclusion: without it the context fails to start.

## Configuration and debugging

The `spring.jpa` and Hibernate settings are removed from every `application.yml`, and nothing replaces them. Statement timeouts and pgpool load-balance routing work as before. The Hibernate statistics metrics are gone too: nothing in `charts/` used them.

| To log                 | On main                                                | Now                                                          |
| ---------------------- | ------------------------------------------------------ | ------------------------------------------------------------ |
| SQL statements         | `org.hibernate.SQL: debug`                             | `org.springframework.jdbc.core.JdbcTemplate: debug`          |
| Bound parameter values | `org.hibernate.type.descriptor.sql.BasicBinder: trace` | `org.springframework.jdbc.core.StatementCreatorUtils: trace` |

Set these under `logging.level`. The importer's `application.yml` has the parameter logger as a commented-out line.

## Checklist

Check these on every PR that touches persistence:

- No `jakarta.persistence`, Hibernate ORM (`org.hibernate`, except Hibernate Validator's `org.hibernate.validator`) or `org.springframework.data.jpa` imports, and no `spring.jpa` settings.
- Every `@Query` is SQL with table and column names, named parameters, and its own `order by` and `limit`.
- Query results are entities, records or `@Value` classes with snake_case aliases, never interfaces, `byte[]` or a `rowMapperClass`.
- A new ordinal enum is in `OrdinalEnums.TYPES`, and a new JSONB type is in `JsonbTypes.READERS`.
- Code that writes an entity calls `insert()` or `update()` when it knows whether the row exists and `save()` otherwise, and bulk writes go through the batch persisters.
- A new composite-id entity is covered by `CompositeIdMappingTest` and `CompositeIdPersistenceTest`.
- `compileAotJava` passes for every native module touched, and persistence changes are tested on v2 (Citus).

The repo's `review-pr` skill already checks the `@Query` rules.
