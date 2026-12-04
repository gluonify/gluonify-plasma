# gluonify-plasma-gdown

gDown over Bolt for customer applications, in three small pieces:

- **`GdownDriver.create()`**: a Neo4j `Driver` towards the platform's gDown **without configuration**. The Bolt address is the one the platform injects (`GLUONIFY_GDOWN_BOLT_URL`, else port 7687 of the service address `GLUONIFY_SERVICE_GDOWN_URL`), the application's token is presented as a bearer token and read again every five minutes (the node agent renews it), and the platform's internal root (`GLUONIFY_CA_FILE`) is added to the certificates the driver trusts. Outside the platform the resolution of `gluonify-plasma-services` applies: `GLUONIFY_SERVICE_GDOWN_URL` and `GLUONIFY_GDOWN_TOKEN[_FILE]` as an override, or the developer's zone after `gluonify login`. TLS is mandatory: a plain `bolt://` address is accepted only towards the local machine or a private network; a certificate is never trusted blindly (`+ssc` is read as `+s`).
- **`WideNumbers`**: gDown's integers beyond 64 bits (`INT128`, `UINT64`…), `FLOAT128`/`FLOAT256` values and exact decimals (`DECIMAL(p, s)`, GQL batch G11) travel over Bolt as their decimal text (`cast("p", "DECIMAL(10, 2)")` casts a text parameter to a decimal type). `WideNumbers.integer(BigInteger)` and `decimal(BigDecimal)` make a parameter, `WideNumbers.cast("p", "INT128")` the `CAST($p AS INT128)` that gives it its type in the statement, `integer(Value)` and `decimal(Value)` read a result back whatever its Bolt form.
- **Converters**: `io.gluonify.plasma.gdown.ogm.BigIntegerConverter` / `BigDecimalConverter` for Neo4j-OGM (`@Convert`), `io.gluonify.plasma.gdown.springdata.BigIntegerPropertyConverter` / `BigDecimalPropertyConverter` for Spring Data Neo4j (`@ConvertWith`). A value that fits a Bolt integer is stored as one; a wider one is stored as its text (a statement with `CAST` stores the typed value). A Bolt float is read as its shortest decimal text (`BigDecimal.valueOf`).

## Markers read by the builder

The jar carries two markers, read by Bup (gluonify-bup) by their entry name in the jars of the `io.gluonify.plasma` group on the application's runtime classpath (their content, the marker's own name, is not read):

| Entry | Bup infers | What the application gets |
|---|---|---|
| `META-INF/gluonify/services/gdown` | `?gdown` added to `uses` (Bup also infers it from the Neo4j driver, Neo4j-OGM, Spring Data Neo4j and `quarkus-neo4j`) | the gDown address (`GLUONIFY_SERVICE_GDOWN_URL`, `GLUONIFY_GDOWN_BOLT_URL`) and its token, the network towards gDown |
| `META-INF/gluonify/gdown-database` (decision of the user, 2026-12-04; first in the SDK version after 0.7.5) | `gdownDatabase: true` (`GdownDatabaseInference.MARKER`), when nothing is declared and no packaged configuration already references `${GLUONIFY_GDOWN_DATABASE\|USER\|PASSWORD}` | a **dedicated gDown database**: its own Raft group, a confined account, and the variables `GLUONIFY_GDOWN_DATABASE`, `GLUONIFY_GDOWN_USER` and `GLUONIFY_GDOWN_PASSWORD` (the password as a secret); the database is never deleted with a redeployment |

A declared `gdownDatabase` (build request or `gluonify.json`) always wins: `"gdownDatabase": false` switches the inference off, which an application must declare when it wants no dedicated database or when its organization's contract sets `services.gdownDatabase=false` (Higgs refuses the deployment otherwise). Bup's build log names the origin, for example `dedicated gDown database: true (inferred: gluonify-plasma-gdown (META-INF/gluonify/gdown-database))`.

`GdownDriver` itself is unchanged: it still presents the application's token as a bearer token, reads none of the three variables and names no database, so its sessions go where the server sends that token. An application reaches its dedicated database through its own configuration of those variables (the confined account, as gluonify-source does). Making the driver select the dedicated database, and choosing which credential it then presents, is a later design (plasma `plan.md`).

## Dependencies

Java 17. Two mandatory dependencies, transitive and dependency-free: `gluonify-plasma-sdk` and `gluonify-plasma-services`. The client libraries are **never transitive**: the application brings its own Neo4j Java driver (5.x or 6.x; compiled against 5.28), and, if it uses them, Neo4j-OGM (compiled against 5.0) or Spring Data Neo4j (compiled against 7.5). The converter classes load only when their framework is on the classpath.

```xml
<dependency>
  <groupId>io.gluonify.plasma</groupId>
  <artifactId>gluonify-plasma-gdown</artifactId>
  <version>${gluonify.plasma.version}</version>
</dependency>
<dependency>
  <groupId>org.neo4j.driver</groupId>
  <artifactId>neo4j-java-driver</artifactId>
  <version>5.28.15</version>
</dependency>
```

## Example

```java
try (Driver driver = GdownDriver.create(); Session session = driver.session()) {
    BigInteger amount = new BigInteger("170141183460469231731687303715884105727");
    session.run("CREATE (:Payment {amount: " + WideNumbers.cast("amount", "INT128") + "})", Map.of("amount", WideNumbers.integer(amount)));
    Value v = session.run("MATCH (p:Payment) RETURN p.amount").single().get(0);
    BigInteger back = WideNumbers.integer(v); // the text gDown sends for a wide integer, or a Bolt integer
}
```

A statement in the GQL language mode may also write the literal: `CYPHER ql=GQL CREATE (:Payment {amount: 170141183460469231731687303715884105727})`.

## Tests

`WideNumbersTest`, `GdownDriverTest` (settings, schemes, trust, token manager; the driver is built without connecting), `BigIntegerConverterTest`, `BigDecimalConverterTest`, `PropertyConverterTest`, `ServiceMarkerTest` (both markers in `target/classes`), and `GdownDatabaseMarkerIT` (failsafe, after `package`: the built jar copied as Bup copies the runtime classpath, `<group>.<artifact>-<version>.jar`, and looked up for `META-INF/gluonify/gdown-database` as Bup does; both markers are files of the jar).
