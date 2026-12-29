# Lithography scheduler source reconstruction

The ten Java files under `src/main/java/com/litho/scheduler` were reconstructed from the 96 photographed editor views in Java Code.pdf. The paths follow the editor breadcrumbs.

| PDF pages | Source path relative to the scheduler package |
| --- | --- |
| 1–18 | application/MainScheduler.java |
| 19–24 | engine/cp/CpModelBase.java |
| 25–31 | engine/cp/ModelIndex.java |
| 32–38 | engine/cp/ModelObjectives.java |
| 39–64 | engine/cp/ModelRules.java |
| 65–77 | engine/cp/ModelVariables.java |
| 78–81 | engine/lot/LotSchedulerEngine.java |
| 82–89 | engine/lot/ModelSolutions.java |
| 90–93 | engine/preprocess/ModelIndex.java |
| 94–96 | engine/preprocess/ModelObjectives.java |

## Review before integration

The files reproduce the visible classes and methods with normalized formatting, condensed control flow and imports, and abbreviated comments and logging. Some identifiers and expressions were interpreted from blurry or partially obscured text. Line numbers in this table refer to the editor in the photos.

| Location | What to verify |
| --- | --- |
| Page 24, CpModelBase.solve | The photo ends at the exception handler. The return of isSolved and closing braces are inferred. |
| Pages 50–51, ModelRules.reticleBufferTime | Original lines 344–389 are missing. The second history case mirrors the first. The case with two unscheduled tasks uses an inferred ordering and transfer buffer. Verify the signs, assignment conditions and timing against the original before scheduling. |
| Pages 72–73, ModelVariables.buildIntervalsPerResource | The fixed machine interval insertion spans the photo boundary. Its endpoints were inferred from the adjacent variables and the fixed reticle case. |

## Validation and dependencies

All ten files passed a JDK 21 syntax parse. Full compilation and scheduling tests require the rest of the project. The PDF omits the build configuration, domain, port, common and util classes, engine.qt.QtCheckEngine, engine.preprocess.ModelPreprocess and engine.preprocess.ModelVariables. The sources also use Google OR-Tools, Lombok and SLF4J. Merge the package tree into a copy of the matching project to check type names, configuration constants and method signatures.
