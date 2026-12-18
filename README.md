
# Marduk

Marduk orchestrates the import pipeline for timetable data in Entur's national journey-planning platform: it receives the datasets delivered by the data providers, has them validated and filtered, publishes them on the [Entur Open Data Portal](https://developer.entur.org/stops-and-timetable-data) and triggers the downstream exports (GTFS, journey planner graph).

Marduk does not validate, filter or transform NeTEx data itself. It moves files between buckets, sends work to specialised components over Google PubSub and reacts to their status messages.

> **Two import pipelines exist during a migration period.**
> The [import pipeline](#import-pipeline) described first is the target. It filters the delivered files and publishes them without loading them into a database.
> The [legacy import pipeline](#legacy-import-pipeline-being-phased-out), based on Chouette, is being phased out. Codespaces are migrated one at a time; the migration is planned to be complete in early 2027.

# Data input channels
Marduk receives datasets from the following channels:
- File upload from the operator portal
- File upload from the administration console ([Ninkasi](https://github.com/entur/ninkasi))
- File transfer via a REST API (the timetable API, see `api/`)
- Internal PubSub messaging for flight data ([Extime](https://github.com/entur/extime))
- Flexible transport timetables edited in Nplan ([Uttu](https://github.com/entur/uttu) and [Enki](https://github.com/entur/enki)), see [Flexible transport data](#flexible-transport-data)

Input data are NeTEx datasets that follow the [Nordic NeTEx Profile](https://enturas.atlassian.net/wiki/spaces/PUBLIC/pages/728891481/Nordic+NeTEx+Profile). NeTEx is the only input format. GTFS is produced as an export only (see step 9 of the import pipeline).

Marduk performs basic checks on a received file (valid zip archive, file names and encoding, data format, not a duplicate of an earlier delivery) before starting the import.

# Import pipeline

```mermaid
flowchart TD
    A[Delivery from the data provider] --> B[1. Pre-validation - Antu]
    B -->|failed| X[Rejected: the previous publication stays]
    B -->|ok| C[2. Archive of the delivery - Nisaba]
    C --> D[3. Service links - Servicelinker]
    D --> E[4. Filtering - Ashur]
    E --> F[5. Validation of the filtered dataset - Antu]
    F -->|failed| X
    F -->|ok| G[6. Merge with the flexible transport dataset]
    G --> H[7. Validation of the merged dataset - Antu]
    H -->|failed| X
    H -->|ok| I[8. Publication]
    I --> J[9. GTFS export, journey planner graph, notifications]
```

1. **Pre-validation** ([Antu](https://github.com/entur/antu))  
Antu validates the delivered dataset against the XML Schema and the Nordic NeTEx Profile.
2. **Archive of the delivery** ([Nisaba](https://github.com/entur/nisaba))  
The delivery that passed pre-validation is handed over to Nisaba, which announces it to internal consumers. It is also kept as the *last successfully pre-validated dataset* of the codespace, the input of the [nightly revalidation](#nightly-revalidation).
3. **Service links** ([Servicelinker](https://github.com/entur/servicelinker))  
Servicelinker adds the `ServiceLink`s (the path between two consecutive stops) that the provider did not deliver, and leaves existing ones untouched. The step is configured per provider and per transport mode and can be switched off. It is not blocking: if it fails, the pipeline continues with the delivery as it was.
4. **Filtering** ([Ashur](https://github.com/entur/ashur), built on [netex-tools](https://github.com/entur/netex-tools))  
Ashur removes what must not or need not be published.
5. **Validation of the filtered dataset** ([Antu](https://github.com/entur/antu))  
Antu validates the output of Ashur with the same profile as in step 1.
6. **Merge with the flexible transport dataset**  
If the codespace has a flexible transport dataset, its files are added to the archive. Files are added as they are; no object is merged or rewritten.
7. **Validation of the merged dataset** ([Antu](https://github.com/entur/antu))  
Only when step 6 added files: Antu validates the combined archive with a profile that checks the two parts against each other (this step mainly checks duplicated ids).
8. **Publication**  
Marduk copies the dataset to the public bucket, where it becomes available on the [Entur Open Data Portal](https://developer.entur.org/stops-and-timetable-data) as `rb_<codespace>-aggregated-netex.zip` (see [Dual NeTEx export](#dual-netex-export-during-the-netex-116-transition) for the folders).
9. **After the publication**  
Marduk requests a GTFS export of the dataset ([Damu](https://github.com/entur/damu)), a rebuild of the journey planner graph ([OpenTripPlanner](https://github.com/opentripplanner/OpenTripPlanner)) and sends a notification that a new export is available.

Every step reports its progress to the job status service ([Nabu](https://github.com/entur/nabu)), which is what the data provider sees in the operator portal.

## What the pipeline changes in a delivery

The published files are the delivered files, with a limited set of changes:
- **Removed by Ashur:** journeys outside the publication window, objects the provider marked as not public, elements outside the scope of the publication (vehicle blocks, for example), and the objects that nothing refers to once these are gone.
- **Added by ServiceLinker**: the `ServiceLink`s the provider did not deliver.
- **Merged by Marduk**: the files of the flexible transport dataset.

The exact filtering rules, and the few elements Ashur normalises, are documented in [Ashur](https://github.com/entur/ashur).

As a consequence **the Open Data portal holds several NeTEx versions**, because each dataset keeps the version its provider declared in `PublicationDelivery/@version`.

## Validation stages and profiles

Marduk asks Antu for a validation at several stages and names the validation profile to apply:

| Stage | Dataset | Antu profile |
|---|---|---|
| Pre-validation, nightly revalidation | the delivery | `Timetable` |
| Validation of the filtered dataset | output of Ashur | same as pre-validation |
| Validation of a flexible transport dataset | export from Nplan | `TimetableFlexibleTransport` |
| | dataset uploaded by the provider | `ImportTimetableFlexibleTransport` |
| Validation of the merged dataset | filtered dataset + flexible transport dataset | `TimetableFlexibleTransportMerging` |

Marduk continues only when Antu reports the dataset as valid. Otherwise the pipeline stops for that delivery, the provider is informed through the job status, and **the dataset published earlier for the codespace stays in place**.

## Nightly revalidation
Some validation rules depend on the date or on reference data that changes, in particular the [Norwegian Stop Place Register](https://stoppested.entur.org/). A dataset that was valid when delivered may refer to a stop place that has since been closed. The publication window of step 4 also moves forward every day.

Every night Marduk takes the last successfully pre-validated delivery of each codespace and runs it through the whole pipeline again, from step 1 (the delivery is not archived a second time). The published file is therefore replaced every night even when the provider delivered nothing: journeys that have left the publication window disappear from it, and service links are computed again.

If the nightly run fails, for instance because the stop place register changed, the file published the day before stays in place.

## Flexible transport data
A codespace can have a second dataset with flexible transport timetables (`FlexibleLine`s). It comes from one of two sources:
- an export from Nplan ([Uttu](https://github.com/entur/uttu) and [Enki](https://github.com/entur/enki)), Entur's editor for flexible transport;
- a NeTEx dataset uploaded by the provider.

The flexible transport dataset is validated on its own, kept next to the main dataset and added to it at step 6. Each of the two parts triggers a new merge and publication when it is renewed; the other part is taken as it was last produced. The flexible transport dataset does not go through Ashur: its content, including journeys in the past, is published as received.

## Private export
Providers that deliver vehicle blocks can retrieve them through the timetable API. For these providers the delivery is filtered a second time with a profile that keeps the `VehicleScheduleFrame` and the journeys that are not public. The result is validated by Antu and stored in a private bucket. It is never copied to the public folders.

## Norway-wide exports
Marduk also assembles the published datasets of all codespaces, together with the stop place and fare zone exports of the stop place register, into the aggregated NeTEx export for Norway, and merges the GTFS exports produced by Damu.

# Legacy import pipeline (being phased out)

> Data providers are progressively migrated to the new import pipeline. The legacy import pipeline will be phased out in early 2027.

The legacy pipeline loads the delivery into a timetable database ([Chouette](https://github.com/entur/chouette)) and generates the published NeTEx files from that database:

1. Pre-validation of the delivery ([Antu](https://github.com/entur/antu)), as in the import pipeline.
2. Import into the provider's work-in-progress database (Chouette).
3. Validation of the imported data (Chouette).
4. Transfer from the provider's database to the central timetable database, which contains only validated data (Chouette).
5. Validation of the transferred data (Chouette), with the same rules as in step 3.
6. NeTEx export from the central database (Chouette).
7. Validation of the exported dataset (Antu), with the same profile as in step 1.
8. Merge with the flexible transport dataset, validation of the merged dataset and publication, as in steps 6 to 9 of the import pipeline.

The nightly revalidation validates the last delivery with Antu, validates the central database with Chouette and generates the export again. The private export with blocks is a second Chouette export.

# Journey planner graph
After each publication Marduk requests a new transit graph from the [OpenTripPlanner](https://github.com/opentripplanner/OpenTripPlanner) graph builder. The OpenStreetMap extract used for the street network is downloaded and cached by a separate Entur service, `osm-data`, which stores it in a bucket together with its checksum. Marduk checks periodically whether that checksum has changed and requests a new street graph when it has. The graph builder reads the extract from the `osm-data` bucket itself.

# Local environment configuration

A minimal local setup requires a database, a Google PubSub emulator and access to a providers repository service ([Baba](https://github.com/entur/baba))

## Marduk database
Marduk uses a database to store the history of imported file names and checksums.  
This is used by the idempotent filter to reject files that have been already imported.
A Docker PostgreSQL database instance can be used for local testing:
```
docker run -p 5432:5432 --name marduk-database -e POSTGRES_PASSWORD=myPostgresPassword postgres:13
```

A test database can be created with the following commands from the psql client:  

```
create database marduk;
create user marduk with password 'mypassword';
ALTER ROLE marduk SUPERUSER;
```

The database configuration is specified in the Spring Boot application.properties file:  

```
# Datasource
spring.datasource.driver-class-name=org.postgresql.Driver
spring.datasource.url=jdbc:postgresql://localhost:5432/marduk
spring.datasource.username=marduk
spring.datasource.password=mypassword
spring.flyway.enabled=true
```

When setting the property `spring.flyway.enabled=true`, the database will be auto-created at application startup.

## Google PubSub emulator
See https://cloud.google.com/pubsub/docs/emulator for details on how to install the Google PubSub emulator.  
The emulator is started with the following command:
```
gcloud beta emulators pubsub start
```
and will listen by default on port 8085.  

The emulator port must be set in the Spring Boot application.properties file as well:  

```
spring.cloud.gcp.pubsub.emulatorHost=localhost:8085
camel.component.google-pubsub.endpoint=localhost:8085
```

## Access to the providers repository service
Access to the providers database is configured in the Spring Boot application.properties file:
```
providers.api.url=http://localhost:11101/services/providers/
```

## Spring boot configuration file
The application.properties file used in unit tests src/test/resources/application.properties can be used as a template.  
The Kubernetes configmap helm/marduk/templates/configmap.yaml can also be used as a template.

## Starting the application locally
- Run `./mvnw package` to generate the Spring Boot jar.
- The application can be started with the following command line:  
  ```java -Xmx500m -Dspring.config.location=/path/to/application.properties -Dfile.encoding=UTF-8 -jar target/marduk-0.0.1-SNAPSHOT.jar```
