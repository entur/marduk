
# Marduk

Marduk orchestrates the timetable data import pipelines.

# Data input channels
Marduk receives datasets from the following channels:
- File upload from the operator portal ([Bel](https://github.com/entur/bel))
- File upload from the administration console ([Ninkasi](https://github.com/entur/ninkasi))
- File transfer via a REST API
- Internal PubSub messaging for flight data ([Extime](https://github.com/entur/extime))

Input data are primarily NeTEx datasets. GTFS datasets are still in use but will ultimately be migrated to NeTEx.

# Data import workflow
Marduk performs basic validation checks on the input files (check that the file is a valid zip archive, simple data format check) and then initiates the import workflow.

There are two import pipelines:
* the **Chouette pipeline** builds the published dataset by importing it into a timetable database ([Chouette](https://github.com/entur/chouette)) and exporting it again.
* the **Ashur pipeline** does not use a timetable database: it transforms the uploaded NeTEx dataset directly with [Ashur](https://github.com/entur/ashur), which filters and normalises the dataset in place. Marduk's own database is used in both pipelines, for the import history and the idempotent filter.

Both pipelines start with the same Antu pre-validation and converge again at the merge with flexible transport data, so everything downstream of the merge (post-validation of the merged dataset, publication, GTFS export, graph update) is shared.

The pipeline is selected per data provider: the Ashur pipeline runs when it is enabled globally (`marduk.experimental-import.enabled`) **and** the provider has `enableExperimentalImport` set in the provider repository ([Baba](https://github.com/entur/baba)). Every other provider runs the Chouette pipeline. The Ashur pipeline is referred to as the *experimental import* in the code and lives in the package `no.rutebanken.marduk.routes.experimental`.

## Chouette pipeline
1. Pre-validation of NeTEx data ([Antu](https://github.com/entur/antu))  
Antu runs a set of validation rules against the NeTEx dataset (XML Schema validation, XPath queries, ...).
2. Import of NeTEx data into the data provider timetable database ([Chouette](https://github.com/entur/chouette))  
Chouette imports the NeTEx data into an intermediate, work-in-progress database.
3. Validation of the imported data ([Chouette](https://github.com/entur/chouette))  
Chouette runs a second set of validation rules on the intermediate database.
4. Transfer from the data provider database to the central timetable database  ([Chouette](https://github.com/entur/chouette))  
Chouette copies the timetable data from the intermediate database to the central database. The central database contains only validated data. 
5. Validation of the transferred timetable data ([Chouette](https://github.com/entur/chouette))  
Chouette runs the same set of validation rules as in step 3. 
6. NeTEx export ([Chouette](https://github.com/entur/chouette))  
Chouette exports the timetable data into a NeTEx archive.
7. NeTEx export post-validation ([Antu](https://github.com/entur/antu))  
Antu runs the same set of validation rules as in step 1. against the exported NeTEx dataset.
8. Merge with flexible transport data  
Marduk merges the export with the flexible timetables of the same codespace (see [Integration with flexible transport data](#integration-with-flexible-transport-data)) and post-validates the merged dataset in Antu.
9. Publication of validated NeTEx datasets  
Marduk publishes the validated datasets on [Entur Open Data Portal](https://developer.entur.org/stops-and-timetable-data)
10. Update of the journey planner graph  
Marduk triggers a rebuild of the journey planner graph so that it reflects the latest version of timetable data ([OTP](https://github.com/opentripplanner))

## Ashur pipeline
1. Pre-validation of NeTEx data ([Antu](https://github.com/entur/antu))  
Identical to step 1 of the Chouette pipeline.
2. Service link enrichment ([Servicelinker](https://github.com/entur/servicelinker))  
Servicelinker adds the ServiceLinks that the dataset is missing, routing between consecutive stops with OSRM. This step is optional: it is skipped when linking is disabled globally (`servicelinker.linkingEnabled`) or when the provider has an empty set of service link modes configured, and it is restricted to the configured modes otherwise. If the enrichment fails the pipeline continues with the unenriched dataset.
3. Filtering ([Ashur](https://github.com/entur/ashur))  
Ashur filters and normalises the dataset with the `StandardImportFilter` profile, which drops expired data and blocks. This replaces steps 2 to 6 of the Chouette pipeline: the data is never loaded into a timetable database, the published dataset is derived directly from the uploaded file.
4. NeTEx export post-validation ([Antu](https://github.com/entur/antu))  
Marduk first verifies the filtering report returned by Ashur (that the dataset was filtered with the profile Marduk asked for), then runs the same Antu post-validation as step 7 of the Chouette pipeline against the filtered dataset.
5. Merge with flexible transport data, 6. Publication, 7. Graph update  
Identical to steps 8 to 10 of the Chouette pipeline.

Since no Chouette referential lock serialises the imports of a codespace, every intermediate blob path in the Ashur pipeline is keyed by correlation ID so that parallel imports of the same codespace stay isolated.

## NeTEx export with blocks
The private NeTEx export containing blocks is produced by a separate pass after the ordinary export has been post-validated, in both pipelines. The Chouette pipeline runs a second Chouette export (`ChouetteExportNetexBlocksQueue`); the Ashur pipeline re-filters the dataset as it was before standard filtering with the `IncludeBlocksAndRestrictedJourneysFilter` profile (`ExportNetexBlocksQueue`). The result is post-validated in Antu and stored in the internal bucket in both cases. The pass only runs for providers that have the blocks export enabled.

# Periodic timetable data revalidation
Some NeTEx validation rules are time-dependent, in particular those that rely on external reference data such as the [Norwegian Stop Place Register](https://stoppested.entur.org/).
It is necessary to revalidate periodically the imported datasets to guarantee that they still refer to valid stop places. Revalidation allows also for pruning expired data, such as trip  whose effective date is in the past.  
Marduk schedules a nightly revalidation of every dataset which triggers a regeneration of each NeTEx export file. Expired data are removed from the new exports.
The revalidation follows the pipeline configured for the provider: datasets on the Chouette pipeline are revalidated in Chouette, datasets on the Ashur pipeline are re-enriched and re-filtered from the last successfully pre-validated file.

# Dual NeTEx export during the NeTEx 1.16 transition
NeTEx 1.16 ([netex-java-model 2.0.16](https://github.com/entur/netex-java-model/releases/tag/v2.0.16)) changes the structure of `DatedServiceJourney` in a non backward-compatible way.
While consumers migrate, Marduk publishes every dataset (and the Norway aggregated export) in three folders of the public bucket:
* `outbound/netex-dsj-new/`: the dataset as exported by the import pipeline, with the NeTEx 1.16 `DatedServiceJourney` structure (`replacedJourneys`)
* `outbound/netex-dsj-legacy/`: the dataset with the NeTEx 1.15 `DatedServiceJourney` structure (repeated `DatedServiceJourneyRef`), produced by the `NeTExDowngrader` (the stop place export contains no `DatedServiceJourney` and is not transformed)
* `outbound/netex/`: the default folder, a copy of the variant selected by `netex.export.dsj.default.variant` (`legacy` first, then `new`)

`legacy` and `new` name the `DatedServiceJourney` replacement structure, not the NeTEx version of the dataset. Only the datasets that contain replacement information are converted; a dataset without it is copied between the folders unchanged and keeps the NeTEx version the pipeline exported, which is NeTEx 1.16 once Chouette has migrated. A legacy folder therefore holds a mix of NeTEx versions, all of them free of the 1.16 replacement structure.

The two other export channels follow the same principle:
* the private export (NeTEx with blocks) is stored in the internal bucket both as produced (`chouette/netex-with-blocks/`) and as a legacy copy (`chouette/netex-with-blocks-dsj-legacy/`). When the request does not specify a variant, the timetable API download endpoint returns the variant selected by `netex.export.dsj.api.default.variant` (`legacy` first, then `new`); the query parameter `dsjcompatibility=new` selects the NeTEx 1.16 structure and `dsjcompatibility=legacy` the NeTEx 1.15 structure.
* the original dataset uploaded to Nisaba (`imported/`) is accompanied by a legacy copy in `imported-dsj-legacy/`.

Only the datasets of the codespaces listed in `netex.dsj.codespaces` (VYG, GOA, SJN) contain DatedServiceJourneys with replacement information, the only construct that differs between NeTEx 1.15 and 1.16; the legacy variant of the other datasets is a plain copy.

Once the import pipeline works with NeTEx 1.16 (`netex.import.dsj.upgrade.enabled`), datasets uploaded by these codespaces that still contain NeTEx 1.15 files are upgraded to NeTEx 1.16 with the `NeTExUpgrader` right after the file classification; the upgraded dataset replaces the uploaded file.

Since the upgrade overwrites the uploaded file, the dataset is first copied as it was uploaded next to the upgraded one, in the same folder of the internal bucket, under the same name postfixed by `-original-v115` (`inbound/received/rb_vyg/netex.zip` → `inbound/received/rb_vyg/netex-original-v115.zip`). The copy is only taken when the upgrade actually converted a file, so a dataset already in NeTEx 1.16 leaves none; it is listed and downloaded through the timetable API like any other file of the provider, and the next upgrade of that dataset replaces it.

The dual export is controlled by `netex.export.dsj.enabled`. The current exports of all providers can be (re)distributed to the three folders (and the private exports downgraded) with `POST /timetable_admin/export/netex/dsj` (or `POST /timetable_admin/{providerId}/export/netex/dsj` for a single provider).

# GTFS export
In addition to orchestrating NeTEx data export, Marduk triggers also an export of GTFS data ([Damu](https://github.com/entur/damu)) 

# Integration with flexible transport data
Marduk merges the NeTEx datasets containing flexible timetables generated in NPlan ([Uttu](https://github.com/entur/uttu) and [Enki](https://github.com/entur/enki)) with the ordinary dataset of the same codespace.
This is where the two import pipelines converge: the ordinary dataset is the Chouette export for a provider on the Chouette pipeline and the Ashur output for a provider on the Ashur pipeline.
The merge is also triggered by the post-validation of a flexible dataset, which carries the correlation ID of the flexible import rather than that of the ordinary one. On the Ashur pipeline the correlation-keyed path then holds no ordinary dataset, so the merge falls back to a stable per-referential path holding the most recent Ashur output for the codespace.

# Journey planner street graph update
[OpenTripPlanner](https://github.com/opentripplanner) relies on OpenStreetMap data to calculate the first/last leg of a journey (walk from start point or to destination point).
Marduk schedules a nightly download of OpenStreetMap data that in turn is used by OpenTripPlanner to build an updated street graph.

# Deployment

EnTur deploys Marduk using [Harness](https://app.harness.io/ng/account/8VwWgE0WRK67_PWDpkooNA/all/cd/orgs/entur/projects/ror/services/marduk)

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
