# gluonify-plasma-gdown

gDown over Bolt for customer applications, in three small pieces:

- **`GdownDriver.create()`**: a Neo4j `Driver` towards the platform's gDown **without configuration**. The Bolt address is the one the platform injects (`GLUONIFY_GDOWN_BOLT_URL`, else port 7687 of the service address `GLUONIFY_SERVICE_GDOWN_URL`), the application's credential is presented (see [Credential and database](#credential-and-database)), and the platform's internal root (`GLUONIFY_CA_FILE`) is added to the certificates the driver trusts. Outside the platform the resolution of `gluonify-plasma-services` applies: `GLUONIFY_SERVICE_GDOWN_URL` and `GLUONIFY_GDOWN_TOKEN[_FILE]` as an override, or the developer's zone after `gluonify login`. TLS is mandatory: a plain `bolt://` address is accepted only towards the local machine or a private network; a certificate is never trusted blindly (`+ssc` is read as `+s`).
- **`WideNumbers`**: gDown's integers beyond 64 bits (`INT128`, `UINT64`…), `FLOAT128`/`FLOAT256` values and exact decimals (`DECIMAL(p, s)`, GQL batch G11) travel over Bolt as their decimal text (`cast("p", "DECIMAL(10, 2)")` casts a text parameter to a decimal type). `WideNumbers.integer(BigInteger)` and `decimal(BigDecimal)` make a parameter, `WideNumbers.cast("p", "INT128")` the `CAST($p AS INT128)` that gives it its type in the statement, `integer(Value)` and `decimal(Value)` read a result back whatever its Bolt form.
- **Converters**: `io.gluonify.plasma.gdown.ogm.BigIntegerConverter` / `BigDecimalConverter` for Neo4j-OGM (`@Convert`), `io.gluonify.plasma.gdown.springdata.BigIntegerPropertyConverter` / `BigDecimalPropertyConverter` for Spring Data Neo4j (`@ConvertWith`). A value that fits a Bolt integer is stored as one; a wider one is stored as its text (a statement with `CAST` stores the typed value). A Bolt float is read as its shortest decimal text (`BigDecimal.valueOf`).

## Markers read by the builder

The jar carries two markers, read by Bup (gluonify-bup) by their entry name in the jars of the `io.gluonify.plasma` group on the application's runtime classpath (their content, the marker's own name, is not read):

| Entry | Bup infers | What the application gets |
|---|---|---|
| `META-INF/gluonify/services/gdown` | `?gdown` added to `uses` (Bup also infers it from the Neo4j driver, Neo4j-OGM, Spring Data Neo4j and `quarkus-neo4j`) | the gDown address (`GLUONIFY_SERVICE_GDOWN_URL`, `GLUONIFY_GDOWN_BOLT_URL`) and its token, the network towards gDown |
| `META-INF/gluonify/gdown-database` (decision of the user, 2026-12-04; first in the SDK version after 0.7.5) | `gdownDatabase: true` (`GdownDatabaseInference.MARKER`), when nothing is declared and no packaged configuration already references `${GLUONIFY_GDOWN_DATABASE\|USER\|PASSWORD}` | a **dedicated gDown database**: its own Raft group, a confined account, and the variables `GLUONIFY_GDOWN_DATABASE`, `GLUONIFY_GDOWN_USER` and `GLUONIFY_GDOWN_PASSWORD` (the password as a secret); the database is never deleted with a redeployment |

A declared `gdownDatabase` (build request or `gluonify.json`) always wins: `"gdownDatabase": false` switches the inference off, which an application must declare when it wants no dedicated database or when its organization's contract sets `services.gdownDatabase=false` (Higgs refuses the deployment otherwise). Bup's build log names the origin, for example `dedicated gDown database: true (inferred: gluonify-plasma-gdown (META-INF/gluonify/gdown-database))`.

`GdownDriver` presents the confined account of that database on the platform, and its sessions land in it: see below.

## Credential and database

Decision of the user, 2026-12-08 (option B2 of the design `.horizon/lanes/round55-plasma-gdown-driver-design.md`): an application with a dedicated database uses the confined account the platform already gives it; no new credential, no new gDown rule.

| Where | Credential `GdownDriver` presents | Database of a session that names none |
|---|---|---|
| On the platform (`GLUONIFY_ENVIRONMENT` set), `GLUONIFY_GDOWN_USER` and `GLUONIFY_GDOWN_PASSWORD` both set and not blank | the confined account, Bolt `basic` (read once, at creation: the variables are fixed until a restart) | the account's home database, its dedicated database (the account has no right elsewhere). Higgs sets it (gluonify-higgs `plan.md`, home database of the confined account); on a platform that does not yet, such a session is refused on the default database: name it with `database()` |
| On the platform without them (no dedicated database) | the application's token from `GLUONIFY_GDOWN_TOKEN_FILE` as a bearer token, read again every five minutes; none without a token (as before) | the server's default |
| Outside the platform (override `GLUONIFY_SERVICE_GDOWN_URL`, or the developer's zone) | the override's or the developer's bearer token, even when the account variables are set | the server's default, or the principal's home database |

An application on an earlier SDK is unchanged (bearer token or none), as is one that configures its own driver. `GdownDriver.database()` returns `GLUONIFY_GDOWN_DATABASE` (stripped; empty when absent or blank), for an application that names its database: `driver.session(SessionConfig.forDatabase(GdownDriver.database().orElseThrow()))`. The password is never part of a message, a log line or a `toString` (`Account[user=…, password=(hidden)]`); the driver itself logs nothing (its default logging).

### Configuration

| Variable | Set by | Read by `GdownDriver` |
|---|---|---|
| `GLUONIFY_GDOWN_BOLT_URL` | the platform (`uses: gdown`) | the Bolt address; else port 7687 of `GLUONIFY_SERVICE_GDOWN_URL` |
| `GLUONIFY_SERVICE_GDOWN_URL` | the platform, or the developer as an override | the service address (resolution of `gluonify-plasma-services`) |
| `GLUONIFY_GDOWN_TOKEN_FILE`, `GLUONIFY_GDOWN_TOKEN` | the platform, or the developer as an override | the bearer token, when no confined account is presented |
| `GLUONIFY_CA_FILE` (alias `GLUONIFY_GDOWN_CA_FILE`) | the platform | the internal root added to the trusted certificates |
| `GLUONIFY_GDOWN_DATABASE` | the platform (`gdownDatabase: true`) | `GdownDriver.database()` only |
| `GLUONIFY_GDOWN_USER`, `GLUONIFY_GDOWN_PASSWORD` | the platform (`gdownDatabase: true`; the password is a generated secret) | the confined account, on the platform only |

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

`WideNumbersTest`, `GdownDriverTest` (settings, schemes, trust, token manager, the confined account and `database()`; a driver built without connecting, then against `FakeBolt`, a local Bolt server that answers the handshake and refuses the `HELLO`: the account is presented as `basic` on the platform, the bearer token or none otherwise, and neither the exception chain, the driver's text nor any log record carries the password), `BigIntegerConverterTest`, `BigDecimalConverterTest`, `PropertyConverterTest`, `ServiceMarkerTest` (both markers in `target/classes`), and `GdownDatabaseMarkerIT` (failsafe, after `package`: the built jar copied as Bup copies the runtime classpath, `<group>.<artifact>-<version>.jar`, and looked up for `META-INF/gluonify/gdown-database` as Bup does; both markers are files of the jar).
