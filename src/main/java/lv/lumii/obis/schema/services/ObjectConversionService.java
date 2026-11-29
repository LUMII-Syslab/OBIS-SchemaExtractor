package lv.lumii.obis.schema.services;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import lv.lumii.obis.schema.model.v1.Schema;
import org.springframework.stereotype.Service;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

@Service
public class ObjectConversionService {

    @Nullable
    public String getJsonSchemaString(@Nonnull Schema schema) {
        ObjectMapper mapper = new ObjectMapper();
        mapper.setSerializationInclusion(Include.NON_NULL);
        try {
            return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(schema);
        } catch (Exception e) {
            e.printStackTrace();
        }
        return null;
    }

    @Nullable
    public String getJsonFromObject(@Nonnull Object object) {
        ObjectMapper mapper = new ObjectMapper();
        mapper.setSerializationInclusion(Include.NON_NULL);
        try {
            return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(object);
        } catch (Exception e) {
            e.printStackTrace();
        }
        return null;
    }

    /**
     * Serializes the object as pretty-printed UTF-8 JSON straight to the file, without building the whole JSON
     * in memory first. Use this for large results: a JSON String is limited by the JVM to ~1 billion characters
     * (~2 billion if it contains only Latin-1 characters), and a big schema can exceed that.
     * The JSON is first written to a temporary file next to the target and moved in place only when complete,
     * so a failed write never leaves a truncated file under the target name.
     */
    public void writeJsonToFile(@Nonnull Object object, @Nonnull Path file) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        mapper.setSerializationInclusion(Include.NON_NULL);
        Path tempFile = file.resolveSibling(file.getFileName() + ".part");
        try {
            mapper.writerWithDefaultPrettyPrinter().writeValue(tempFile.toFile(), object);
            Files.move(tempFile, file, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    @Nullable
    public <T> T getObjectFromJsonStream(@Nonnull InputStream inputStream, Class<T> objectToConvert) {
        ObjectMapper mapper = new ObjectMapper();
        try {
            return mapper.readValue(inputStream, objectToConvert);
        } catch (Exception e) {
            e.printStackTrace();
        }
        return null;
    }

    @Nullable
    public String getYamlFromObject(@Nonnull Object object) {
        ObjectMapper mapper = YAMLMapper.builder()
                .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                .disable(YAMLGenerator.Feature.USE_NATIVE_TYPE_ID)
                .build();
        mapper.setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY);
        try {
            return mapper.writer().writeValueAsString(object);
        } catch (Exception e) {
            e.printStackTrace();
        }
        return null;
    }

    @Nullable
    public <T> T getObjectFromYamlStream(@Nonnull InputStream inputStream, Class<T> objectToConvert) throws Exception {
        ObjectMapper mapper = new ObjectMapper(new YAMLFactory());
        mapper.setSerializationInclusion(Include.NON_NULL);
        mapper.configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false);
        mapper.setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY);
        return mapper.readValue(inputStream, objectToConvert);
    }

}
