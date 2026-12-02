package lv.lumii.obis.rest.app;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import lv.lumii.obis.schema.constants.SchemaConstants;
import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorRequestDto;
import lv.lumii.obis.schema.services.extractor.v2.SchemaExtractor;
import lv.lumii.obis.schema.services.*;
import lv.lumii.obis.schema.services.logging.ExtractionLog;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.annotation.Nonnull;

import javax.annotation.Nullable;
import javax.ws.rs.core.MediaType;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;

import static lv.lumii.obis.schema.constants.SchemaConstants.GLOBAL_SPARQL_QUERIES_PATH;

/**
 * REST Controller to process Schema Extractor web requests.
 */
@RestController
@RequestMapping("/schema-extractor-rest/v2")
@Tag(name = "Services V2")
@Slf4j
@Setter
public class SchemaExtractorControllerV2 {

    private static final String SCHEMA_EXTRACT_MESSAGE_START = "Starting to read schema from the endpoint with parameters %s";
    private static final String SCHEMA_EXTRACT_MESSAGE_END = "Completed JSON schema extraction in %s from the specified endpoint with parameters %s";
    private static final String SCHEMA_EXTRACT_MESSAGE_ERROR = "The schema extraction process encountered errors/warnings/messages/notes, please check the messages log file";
    private static final String SCHEMA_EXTRACT_MESSAGE_SAVED_FILE = "JSON schema saved in the file %s";
    private static final String SCHEMA_EXTRACT_MESSAGE_SAVE_FAILED = "Cannot save the JSON schema to the file %s";
    private static final String SCHEMA_EXTRACT_MESSAGE_FULL_PARAMETERS = "Schema extraction parameters %s";

    private static final String SCHEMA_BUILD_PARAMETERS = "Request %s - Starting to build request parameters";
    private static final String SCHEMA_READ_INCLUDED_CLASSES_MESSAGE_START = "Request %s - Starting to read included classes from the CSV file [%s]";
    private static final String SCHEMA_READ_INCLUDED_CLASSES_MESSAGE_END = "Request %s - Completed to read included classes from the CSV file [%s]";
    private static final String SCHEMA_READ_INCLUDED_CLASSES_MESSAGE_ERROR = "Request %s - Cannot read included classes from the CSV file [%s]";
    private static final String SCHEMA_READ_INCLUDED_PROPERTIES_MESSAGE_START = "Request %s - Starting to read included properties from the CSV file [%s]";
    private static final String SCHEMA_READ_INCLUDED_PROPERTIES_MESSAGE_END = "Request %s - Completed to read included properties from the CSV file [%s]";
    private static final String SCHEMA_READ_INCLUDED_PROPERTIES_MESSAGE_ERROR = "Request %s - Cannot read included properties from the CSV file [%s]";
    private static final String SCHEMA_READ_PREFIX_FILE_MESSAGE_START = "Request %s - Starting to read Prefixes from the JSON file [%s]";
    private static final String SCHEMA_READ_PREFIX_FILE_MESSAGE_END = "Request %s - Completed to read Prefixes from the JSON file [%s]";
    private static final String SCHEMA_READ_PREFIX_FILE_MESSAGE_ERROR = "Request %s - Cannot read Prefixes from the JSON file [%s]";

    private static final String SCHEMA_EXTRACT_EXCEPTION_INTERNAL_ERROR = "Internal server error, stopping the schema extractor for this execution. Please check logs for more details";
    private static final String SCHEMA_EXTRACT_EXCEPTION_NO_CONFIG_FILE = "Valid configuration file is not provided";

    private static final DateTimeFormatter dateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss");

    @Autowired
    private SchemaExtractor schemaExtractor;
    @Autowired
    private ObjectConversionService objectConversionService;
    @Autowired
    private SchemaExtractorRequestBuilder requestBuilder;


    @RequestMapping(value = "/endpoint/buildFullSchema", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON)
    @Operation(
            summary = "Extract and analyze data from SPARQL endpoint and build full schema model (version 2)",
            responses = @ApiResponse(responseCode = "200", description = "OK", content = @Content(mediaType = MediaType.APPLICATION_JSON,
                    schema = @io.swagger.v3.oas.annotations.media.Schema(implementation = lv.lumii.obis.schema.model.v2.Schema.class)))
    )
    @SuppressWarnings("unused")
    public ResponseEntity<Resource> buildFullSchemaFromEndpointV2(@Validated @ModelAttribute @ParameterObject @Nonnull SchemaExtractorRequestNew request,
                                                @RequestParam(value = "includedClassesFile", required = false)
                                                @Parameter(description = "Valid CSV file with the list of included classes. To be used, if the created schema is to be restricted to the explicitly listed classes. " +
                                                        "If not specified, all classes will be analyzed.") MultipartFile includedClassesCsvFile,
                                                @RequestParam(value = "includedPropertiesFile", required = false)
                                                @Parameter(description = "Valid CSV file with the list of included properties. To be used, if the created schema is to be restricted to the explicitly listed properties. " +
                                                        "If not specified, all properties will be analyzed.") MultipartFile includedPropertiesCsvFile,
                                                @RequestParam(value = "namespacePrefixFile", required = false)
                                                @Parameter(hidden = true, description = "Valid JSON file with predefined namespaces") MultipartFile namespacePrefixFile,
                                                @RequestParam(value = "enableLogging", required = false, defaultValue = "true")
                                                @Parameter(description = "Enable SPARQL query logging to file on the server") Boolean enableLogging,
                                                @RequestParam(value = "saveThisConfig", required = false, defaultValue = "true")
                                                @Parameter(description = "Save this configuration to a file on the server") Boolean saveConfig) {

        // 1. Create the request object
        SchemaExtractorRequestDto requestDto = requestBuilder.buildRequest(request);
        requestDto.setEnableLogging(enableLogging);

        // the whole processing of this request is logged in a separate log file
        try (ExtractionLog ignored = ExtractionLog.start(requestDto.getEndpointUrl(), requestDto.getGraphName())) {
            return processBuildFullSchemaRequest(requestDto, includedClassesCsvFile, includedPropertiesCsvFile, namespacePrefixFile, saveConfig);
        }
    }

    private ResponseEntity<Resource> processBuildFullSchemaRequest(@Nonnull SchemaExtractorRequestDto requestDto, @Nullable MultipartFile includedClassesCsvFile,
                                                 @Nullable MultipartFile includedPropertiesCsvFile, @Nullable MultipartFile namespacePrefixFile,
                                                 @Nullable Boolean saveConfig) {
        log.info(String.format(SCHEMA_BUILD_PARAMETERS, requestDto.getCorrelationId()));

        // 2. Read included classes from the external CSV file
        if (includedClassesCsvFile != null && !includedClassesCsvFile.isEmpty()) {
            log.info(String.format(SCHEMA_READ_INCLUDED_CLASSES_MESSAGE_START, requestDto.getCorrelationId(), includedClassesCsvFile.getOriginalFilename()));
            try {
                requestBuilder.applyIncludedClasses(requestDto, includedClassesCsvFile.getInputStream());
            } catch (IOException e) {
                log.error(String.format(SCHEMA_READ_INCLUDED_CLASSES_MESSAGE_ERROR, requestDto.getCorrelationId(), includedClassesCsvFile.getOriginalFilename()));
            }
            log.info(String.format(SCHEMA_READ_INCLUDED_CLASSES_MESSAGE_END, requestDto.getCorrelationId(), includedClassesCsvFile.getOriginalFilename()));
        }

        // 3. Read included properties from the external CSV file
        if (includedPropertiesCsvFile != null && !includedPropertiesCsvFile.isEmpty()) {
            log.info(String.format(SCHEMA_READ_INCLUDED_PROPERTIES_MESSAGE_START, requestDto.getCorrelationId(), includedPropertiesCsvFile.getOriginalFilename()));
            try {
                requestBuilder.applyIncludedProperties(requestDto, includedPropertiesCsvFile.getInputStream());
            } catch (IOException e) {
                log.error(String.format(SCHEMA_READ_INCLUDED_PROPERTIES_MESSAGE_ERROR, requestDto.getCorrelationId(), includedPropertiesCsvFile.getOriginalFilename()));
            }
            log.info(String.format(SCHEMA_READ_INCLUDED_PROPERTIES_MESSAGE_END, requestDto.getCorrelationId(), includedPropertiesCsvFile.getOriginalFilename()));
        }

        // 4. Read prefixes from the external JSON file
        if (namespacePrefixFile != null && !namespacePrefixFile.isEmpty()) {
            log.info(String.format(SCHEMA_READ_PREFIX_FILE_MESSAGE_START, requestDto.getCorrelationId(), namespacePrefixFile.getOriginalFilename()));
            try {
                requestBuilder.applyPredefinedNamespaces(requestDto, namespacePrefixFile.getInputStream());
            } catch (IOException e) {
                log.error(String.format(SCHEMA_READ_PREFIX_FILE_MESSAGE_ERROR, requestDto.getCorrelationId(), namespacePrefixFile.getOriginalFilename()));
            }
            log.info(String.format(SCHEMA_READ_PREFIX_FILE_MESSAGE_END, requestDto.getCorrelationId(), namespacePrefixFile.getOriginalFilename()));
        }

        // 5. Load SPARQL queries defined in the system file
        requestDto.setQueries(initializeSparqlQueries());

        try {
            // 6. Save this specific configuration to file
            if (BooleanUtils.isTrue(saveConfig)) {
                writeDataToFile(requestDto.getCorrelationId() + "-config.yml", objectConversionService.getYamlFromObject(requestDto));
            }

            // 7. Build the schema from the endpoint and Save the result JSON schema in file
            Path resultSchemaFile = extractSchema(requestDto);

            // 8. Return the result JSON schema, streamed from the saved file
            return jsonFileResponse(resultSchemaFile);

        } catch (SparqlEndpointException e) {
            log.error(e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage(), e);
        } catch (Exception e) {
            log.error(SCHEMA_EXTRACT_EXCEPTION_INTERNAL_ERROR, e);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, SCHEMA_EXTRACT_EXCEPTION_INTERNAL_ERROR, e);
        }
    }

    @RequestMapping(value = "/endpoint/buildFullSchemaFromConfigFile", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON)
    @Operation(
            summary = "Extract and analyze data from SPARQL endpoint and build full schema model (version 2) using configuration file",
            responses = @ApiResponse(responseCode = "200", description = "OK", content = @Content(mediaType = MediaType.APPLICATION_JSON,
                    schema = @io.swagger.v3.oas.annotations.media.Schema(implementation = lv.lumii.obis.schema.model.v2.Schema.class)))
    )
    @SuppressWarnings("unused")
    public ResponseEntity<Resource> buildFullSchemaFromEndpointV2FromConfigFile(
            @RequestParam(value = "configurationFile")
            @Parameter(description = "Configuration YAML file") MultipartFile configurationFile) {

        // 1. Read request parameters from the configuration YAML file
        String correlationId = SchemaExtractorRequestBuilder.generateCorrelationId();
        log.info(String.format(SCHEMA_BUILD_PARAMETERS, correlationId));
        if (configurationFile == null) {
            log.error(SCHEMA_EXTRACT_EXCEPTION_NO_CONFIG_FILE);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, SCHEMA_EXTRACT_EXCEPTION_NO_CONFIG_FILE);
        }
        SchemaExtractorRequestDto requestDto;
        try {
            requestDto = objectConversionService.getObjectFromYamlStream(configurationFile.getInputStream(), SchemaExtractorRequestDto.class);
        } catch (Exception e) {
            log.error(SCHEMA_EXTRACT_EXCEPTION_NO_CONFIG_FILE, e);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, SCHEMA_EXTRACT_EXCEPTION_NO_CONFIG_FILE, e);
        }
        if (requestDto == null) {
            log.error(SCHEMA_EXTRACT_EXCEPTION_NO_CONFIG_FILE);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, SCHEMA_EXTRACT_EXCEPTION_NO_CONFIG_FILE);
        }

        // 2. Validate the main request parameters
        requestDto.setCorrelationId(correlationId);
        if (StringUtils.isEmpty(requestDto.getEndpointUrl())) {
            log.error("Valid configuration file is not provided, endpoint URL is empty");
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Valid configuration file is not provided, endpoint URL is empty");
        }

        // 3. Load SPARQL queries defined in the system file
        requestDto.setQueries(initializeSparqlQueries());

        // the extraction of this request is logged in a separate log file
        try (ExtractionLog ignored = ExtractionLog.start(requestDto.getEndpointUrl(), requestDto.getGraphName())) {
            try {
                // 4. Build the schema from the endpoint and Save the result JSON schema in file
                Path resultSchemaFile = extractSchema(requestDto);
                // 5. Return the result JSON schema, streamed from the saved file
                return jsonFileResponse(resultSchemaFile);
            } catch (SparqlEndpointException e) {
                log.error(e.getMessage());
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage(), e);
            } catch (Exception e) {
                log.error(SCHEMA_EXTRACT_EXCEPTION_INTERNAL_ERROR, e);
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, SCHEMA_EXTRACT_EXCEPTION_INTERNAL_ERROR, e);
            }
        }
    }

    /**
     * Extracts the schema and saves it to the file {@code <correlationId>.json}, returning that file.
     * The JSON is streamed to the file rather than built as one String: a large schema can exceed the JVM String size
     * limit (~1 billion characters), which would lose the whole extraction result.
     */
    @Nonnull
    private Path extractSchema(@Nonnull SchemaExtractorRequestDto requestDto) {
        log.info(String.format(SCHEMA_EXTRACT_MESSAGE_START, requestDto.printMainParameters()));
        LocalDateTime startTime = LocalDateTime.now();

        Schema schema = schemaExtractor.extractSchema(requestDto);

        LocalDateTime endTime = LocalDateTime.now();
        log.info(String.format(SCHEMA_EXTRACT_MESSAGE_END, calculateExecutionTime(startTime, endTime), requestDto.printMainParameters()));
        if (schema.getHasErrors() || schema.getHasWarnings() || schema.getHasMessages() || schema.getHasNotes()) {
            log.error(SCHEMA_EXTRACT_MESSAGE_ERROR);
        }
        log.info(String.format(SCHEMA_EXTRACT_MESSAGE_FULL_PARAMETERS, objectConversionService.getJsonFromObject(requestDto)));

        schema.setStartTime(dateTimeFormatter.format(startTime));
        schema.setEndTime(dateTimeFormatter.format(endTime));

        // the messages are saved first: they are smaller and help to understand the run even if saving the schema fails
        if (!schema.getMessages().isEmpty()) {
            Path messagesFile = Paths.get(requestDto.getCorrelationId() + "-messages.json");
            try {
                objectConversionService.writeJsonToFile(schema.getMessages(), messagesFile);
            } catch (IOException | RuntimeException e) {
                log.error("Cannot write the data to the file " + messagesFile, e);
            }
        }

        Path schemaFile = Paths.get(requestDto.getCorrelationId() + ".json");
        try {
            objectConversionService.writeJsonToFile(schema, schemaFile);
        } catch (IOException | RuntimeException e) {
            String message = String.format(SCHEMA_EXTRACT_MESSAGE_SAVE_FAILED, schemaFile.toAbsolutePath());
            log.error(message, e);
            throw new IllegalStateException(message, e);
        }
        log.info(String.format(SCHEMA_EXTRACT_MESSAGE_SAVED_FILE, schemaFile));

        return schemaFile;
    }

    /**
     * Returns the JSON file as the response body. Spring streams the file to the client, so the schema is never
     * loaded into memory as a whole.
     */
    @Nonnull
    private ResponseEntity<Resource> jsonFileResponse(@Nonnull Path jsonFile) {
        return ResponseEntity.ok()
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(new FileSystemResource(jsonFile));
    }

    private String calculateExecutionTime(@Nonnull LocalDateTime startLocalDateTime, @Nonnull LocalDateTime endLocalDateTime) {
        return Duration.between(startLocalDateTime, endLocalDateTime).toString().substring(2)
                .replaceAll("(\\d[HMS])", "$1 ")
                .toLowerCase();
    }

    private void writeDataToFile(@Nonnull String fileName, @Nullable String fileContent) {
        if (StringUtils.isEmpty(fileContent)) {
            return;
        }
        try {
            Files.writeString(Paths.get(fileName), fileContent, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("Cannot write the data to the file " + fileName);
        }
    }

    @Nonnull
    protected Map<String, String> initializeSparqlQueries() {
        FileInputStream inputStream = null;
        try {
            inputStream = new FileInputStream(SchemaConstants.GLOBAL_SPARQL_QUERIES_PATH);
            Properties queries = new Properties();
            queries.load(inputStream);
            return queries.entrySet().stream().collect(
                    Collectors.toMap(
                            e -> String.valueOf(e.getKey()),
                            e -> String.valueOf(e.getValue()),
                            (prev, next) -> next, HashMap::new
                    ));
        } catch (IOException e) {
            log.error(String.format("Cannot read SPARQL queries from the config file %s. System defined queries will be used.", GLOBAL_SPARQL_QUERIES_PATH));
        } finally {
            try {
                if (inputStream != null) {
                    inputStream.close();
                }
            } catch (IOException e) {
                log.error("Cannot close input stream when reading SPARQL queries from " + GLOBAL_SPARQL_QUERIES_PATH);
            }
        }
        return new HashMap<>();
    }

}
