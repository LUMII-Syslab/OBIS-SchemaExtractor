# OBIS-SchemaExtractor

OBIS Schema Extractor is a Java-based web application — a REST service for extracting and analyzing data schemas from SPARQL endpoints. It queries an endpoint, infers the structure of the underlying RDF data, and returns a structured JSON schema model.

Consider [extractor wiki](https://github.com/LUMII-Syslab/OBIS-SchemaExtractor/wiki) for user-oriented description and demonstration, usage in SPARQL endpoint schema visualization and analysis pipelines, documentation, execution parameter descriptions and example runs.

**Contents**
- [Running the Application](#running-the-application)
  - [Working Folder](#working-folder)
  - [Option 1: Executable JAR](#option-1-executable-jar)
  - [Option 2: Docker](#option-2-docker)
  - [HTTPS Endpoints Failing with `SSLHandshakeException`](#https-endpoints-failing-with-sslhandshakeexception)
- [Available Services](#available-services)
  - [V2: Build Schema from Endpoint](#v2-build-schema-from-endpoint)
  - [V2: Build Schema from Config File](#v2-build-schema-from-config-file)
- [Archive / Deprecated (V1 Services)](#archive--deprecated-v1-services)
  - [V1: SPARQL Endpoint](#v1-sparql-endpoint)
  - [V1: RDF/OWL File](#v1-rdfowl-file)
- [Development](#development)

---

## Running the Application

### Working Folder

The application reads its optional configuration files from, and writes its results to, the **current working folder** - the folder the application is started from (not the folder of the JAR file). In Docker, the working folder is `/opt/app/data`.

| File / folder | Purpose | When it is read | If it is missing |
|---|---|---|---|
| `queries.properties` | SPARQL queries used by the extractor; edit it to override a query | At every extraction request (no restart needed) | Built-in queries are used (an error is logged for every request) |
| `namespaces.json` | Preferred namespace prefixes for the result schema | At every extraction request | Prefixes are generated automatically (an error is logged) |
| `certs/` | Extra trusted root certificates for HTTPS endpoints, see [below](#https-endpoints-failing-with-sslhandshakeexception) | At startup (restart after changes) | Only the root certificates of the Java installation are trusted |

Written by the application:
- `<request id>.json` - the extracted schema (also returned by the service);
- `<request id>-messages.json` - errors, warnings and notes of the extraction, if any;
- `<request id>-config.yml` - the parameters of the request, if `saveThisConfig=true` (service [Build Schema from Endpoint](#v2-build-schema-from-endpoint));
- `logs/schema-extractor.log` - the application log, and `logs/<endpoint>_<date>_<time>.log` - a separate log file for every extraction run.

The `build` directory of this repository contains the current `queries.properties`, `namespaces.json` and `certs/`, and `example-config.yml` - an example configuration file for the service [Build Schema from Config File](#v2-build-schema-from-config-file) (uploaded with the request, not read from the working folder).

### Option 1: Executable JAR

The application is packaged as an executable JAR and requires Java 25 (e.g. [Eclipse Temurin](https://adoptium.net/temurin/releases/?version=25) or [Oracle JDK](https://www.oracle.com/java/technologies/downloads/#java25)).

1. Install Java 25.
2. Create a working folder and copy into it [`build/schema-extractor-exec.jar`](build/schema-extractor-exec.jar), [`build/queries.properties`](build/queries.properties), [`build/namespaces.json`](build/namespaces.json) and the folder [`build/certs`](build/certs).
3. Run the JAR **from the working folder**:
   ```sh
   cd /path/to/working-folder
   java -jar schema-extractor-exec.jar
   ```
4. Open Swagger UI at [http://localhost:8080/swagger-ui.html](http://localhost:8080/swagger-ui.html).

Options (can be combined):
```sh
# different port
java -jar schema-extractor-exec.jar --server.port=1234
# trusted root certificates from another folder than ./certs
java -jar schema-extractor-exec.jar --schema-extractor.trusted-certs-dir=/path/to/certs
```

### Option 2: Docker

The Docker image contains only the application (Eclipse Temurin Java 25 and the JAR); the working folder in the container is `/opt/app/data`. Mount a host folder there to provide `queries.properties`, `namespaces.json` and certificates, and to keep the results and logs:

1. Create a host folder (e.g. `/path/to/extractor-data`) and copy [`build/queries.properties`](build/queries.properties), [`build/namespaces.json`](build/namespaces.json) and the folder [`build/certs`](build/certs) into it.
2. Run the image with the folder mounted:
   ```sh
   docker pull ghcr.io/lumii-syslab/obis-schemaextractor:latest
   docker run -p 8080:8080 -v /path/to/extractor-data:/opt/app/data ghcr.io/lumii-syslab/obis-schemaextractor:latest
   ```
   On Windows use a Windows path, e.g. `-v C:\extractor-data:/opt/app/data`.
3. Open Swagger UI at [http://localhost:8080/swagger-ui.html](http://localhost:8080/swagger-ui.html).

Without the mount the container still works, but it uses the built-in queries, generated namespace prefixes and only the root certificates of the image's Java (Eclipse Temurin trusts more root CAs than Oracle JDK, e.g. `HARICA TLS RSA Root CA 2021`), and the results and logs are lost when the container is removed.

Extra trusted root certificates go into the `certs` subfolder of the mounted folder (`/path/to/extractor-data/certs`, i.e. `/opt/app/data/certs` in the container); restart the container after changes. To use another folder in the container, add the environment variable `-e SCHEMA_EXTRACTOR_TRUSTED_CERTS_DIR=/absolute/path/in/container`.

Any Spring Boot argument, e.g. `--server.port=1234`, can be added after the image name.

#### Docker Compose

The provided [`docker-compose.yml`](docker-compose.yml) builds the image from the local `build/schema-extractor-exec.jar` (build it first with `mvn package`), maps container port 8080 to host port **3030** and mounts the folder `./extractor-data` as the working folder:

1. Copy `build/queries.properties`, `build/namespaces.json` and the folder `build/certs` into `./extractor-data`. Extra trusted root certificates go into `./extractor-data/certs`.
2. Run (`--build` rebuilds the image after the JAR has changed):
   ```sh
   docker compose up --build
   ```
3. Open Swagger UI at [http://localhost:3030/swagger-ui.html](http://localhost:3030/swagger-ui.html).

### HTTPS Endpoints Failing with `SSLHandshakeException`

Some SPARQL endpoints use certificates issued by a root CA that is missing from the Java trust store of some JDK distributions. For example, `HARICA TLS RSA Root CA 2021` is trusted by Eclipse Temurin, but not by Oracle JDK 25. Such endpoints fail with `SSLHandshakeException` (`PKIX path building failed`).

At startup, the application adds all `.pem`, `.crt` and `.cer` files (PEM or DER) from the `certs` folder in the [working folder](#working-folder) to the Java trust store for all SPARQL requests. No changes to the Java `cacerts` file are needed.
- [`build/certs`](build/certs) contains `HARICA TLS RSA Root CA 2021` - copy the folder into the working folder together with the JAR (see [Executable JAR](#option-1-executable-jar) and [Docker](#option-2-docker)).
- For another endpoint, add its **root** CA certificate (or the endpoint's own certificate, if it is self-signed) to the folder and restart the application. Do not add a regular endpoint certificate: it is usually renewed every year.
- Another folder can be set with `--schema-extractor.trusted-certs-dir=<folder>` or the environment variable `SCHEMA_EXTRACTOR_TRUSTED_CERTS_DIR`; set it to empty to use the Java trust store only.
- The added certificates are listed in the log at startup, e.g. `HTTPS trust store for SPARQL endpoints: 111 JDK default certificates + 1 extra certificates from the folder [...]`.

If the certificate cannot be fixed this way (expired, issued for another host name, or you do not have the root certificate), set `skipCertificateValidation=true` in the request (a request parameter, or the `skipCertificateValidation` key in the configuration file). Certificate validation is then skipped for that extraction only. The schema extractor only reads data and sends no credentials, but without validation the endpoint identity is not verified and the responses could be altered, so use it only for endpoints you trust.

When an extraction fails because of a certificate problem, the error message names the problem (untrusted issuer, expired, wrong host name) and which of the two options applies.

---

## Available Services

Services are documented interactively in Swagger UI at `http://server:port/swagger-ui.html`. To view the V2 services, select the **"Schema Extractor API - Current V2"** specification from the dropdown in the top-right corner of the Swagger UI page.

| Service | Method | Endpoint | Description |
|---|---|---|---|
| [V2: Build Schema from Endpoint](#v2-build-schema-from-endpoint) | `POST` | `/schema-extractor-rest/v2/endpoint/buildFullSchema` | Extract schema from a SPARQL endpoint using request parameters |
| [V2: Build Schema from Config File](#v2-build-schema-from-config-file) | `POST` | `/schema-extractor-rest/v2/endpoint/buildFullSchemaFromConfigFile` | Extract schema from a SPARQL endpoint using a YAML config file |

### V2: Build Schema from Endpoint

Connects to a SPARQL endpoint, extracts and analyzes the RDF data structure, and returns a full schema model as JSON. Parameters are passed as query/form arguments.

Key parameters include the endpoint URL, optional graph name, cardinality calculation mode, subclass and property-relation analysis flags, and optional CSV files to restrict which classes or properties are analyzed. When `saveThisConfig=true` (default), the effective configuration is saved as a YAML file on the server for later reuse.

All parameters and their descriptions are available in Swagger UI under the **"Schema Extractor API - Current V2"** specification.

```sh
curl -X POST "http://localhost:8080/schema-extractor-rest/v2/endpoint/buildFullSchema?endpointUrl=http%3A%2F%2Flocalhost%3A8890%2Fsparql&graphName=MiniUniv&calculateSubClassRelations=true&calculateMultipleInheritanceSuperclasses=true&minimalAnalyzedClassSize=1&requireClasses=true&calculatePropertyPropertyRelations=true&propertyPropertyLinkCheckBackupMode=limitsPlus&calculateSourceAndTargetPairs=true&calculateDomainsAndRanges=true&calculateImportanceIndexes=basic&calculateClosedClassSets=true&calculateCardinalities=propertyLevelAndClassContext&calculateDataTypes=propertyLevelAndClassContext&addIntersectionClasses=yes&enableLogging=true&saveThisConfig=true" \
  -H "accept: application/json" \
  -H "Content-Type: multipart/form-data"
```

Example JSON response: [SampleExtractedSchemaV2.json](build/SampleExtractedSchemaV2.json)

### V2: Build Schema from Config File

Runs the same schema extraction as above, but reads all parameters from an uploaded YAML configuration file instead of individual query parameters. Useful for automating extractions, reproducing a previous run, or managing complex parameter sets.

An example configuration file with all available parameters and their descriptions is provided at [`build/example-config.yml`](build/example-config.yml).

```sh
curl -X POST "http://localhost:8080/schema-extractor-rest/v2/endpoint/buildFullSchemaFromConfigFile" \
  -H "accept: application/json" \
  -F "configurationFile=@build/example-config.yml"
```

---

## Archive / Deprecated (V1 Services)

The V1 services are deprecated and kept for backwards compatibility only. New integrations should use the [V2 services](#available-services) above.

To view V1 services in Swagger UI, select the **"Schema Extractor API - Deprecated V1"** specification from the dropdown in the top-right corner of the Swagger UI page.

| Service | Method | Endpoint | Description |
|---|---|---|---|
| [buildFullSchema (endpoint)](#v1-sparql-endpoint) | `GET` | `/schema-extractor-rest/v1/endpoint/buildFullSchema` | Extract schema from a SPARQL endpoint (version 1) |
| [buildFullSchema (OWL file)](#v1-rdfowl-file) | `POST` | `/schema-extractor-rest/v1/owlFile/buildFullSchema` | Extract schema from an OWL/RDF file, optionally enhanced with endpoint data |

### V1: SPARQL Endpoint

Extracts and analyzes data from a SPARQL endpoint and builds a full schema model. All parameters are passed as query string arguments.

```sh
curl -X GET "http://localhost:8080/schema-extractor-rest/v1/endpoint/buildFullSchema?endpointUrl=http%3A%2F%2Flocalhost%3A8890%2Fsparql&graphName=MiniUniv&version=fewComplexQueries&mode=full&enableLogging=false&excludeSystemClasses=true&excludeMetaDomainClasses=false&excludePropertiesWithoutClasses=true" \
  -H "accept: application/json"
```

Example JSON response: [SampleExtractedSchemaV1.json](build/SampleExtractedSchemaV1.json)

### V1: RDF/OWL File

Reads an uploaded OWL/RDF ontology file and converts it to JSON schema format. Optionally enhances the result with instance data from a SPARQL endpoint if an `endpointUrl` is provided.

```sh
curl -X POST "http://localhost:8080/schema-extractor-rest/v1/owlFile/buildFullSchema?abstractPropertyThreshold=10&propertyInstanceCountThreshold=1000&calculateCardinalities=false" \
  -H "accept: application/json" \
  -H "Content-Type: multipart/form-data" \
  -F "file=@SampleTestOntology.owl;type="
```

Example RDF schema: [SampleTestOntology.owl](build/SampleTestOntology.owl)

Example JSON response: [SampleTestOntology_Schema.json](build/SampleTestOntology_Schema.json)

---

## Development

Clone the repository and build with Maven (requires JDK 25 and Maven 3.10.0 or newer):

```sh
git clone https://github.com/LUMII-Syslab/OBIS-SchemaExtractor.git
cd OBIS-SchemaExtractor
mvn clean install
cd build
java -jar schema-extractor-exec.jar
```

If you are using IntelliJ IDEA, you can start the application by running `SchemaExtractorApplication.java` directly. Set the working directory of the run configuration to `build`, so that `queries.properties` and `namespaces.json` are used (see [Working Folder](#working-folder)).

After startup, Swagger UI is available at [http://localhost:8080/swagger-ui.html](http://localhost:8080/swagger-ui.html).
