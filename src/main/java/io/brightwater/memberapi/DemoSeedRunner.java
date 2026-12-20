package io.brightwater.memberapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Loads the supplied synthetic exports only when explicitly enabled. */
@Component
@ConditionalOnProperty(name = "demo.seed", havingValue = "true")
public class DemoSeedRunner implements ApplicationRunner {
    private final ObjectMapper mapper;
    private final S3IngestionService ingestion;
    private final MemberSchemaAdapter schemas;

    public DemoSeedRunner(ObjectMapper mapper, S3IngestionService ingestion, MemberSchemaAdapter schemas) {
        this.mapper = mapper;
        this.ingestion = ingestion;
        this.schemas = schemas;
    }

    @Override
    public void run(ApplicationArguments args) {
        ingestion.importFiles("brightwater", "classpath:demo (synthetic exports)", this::readExports);
    }

    private S3ExportReader.ExportSet readExports() throws IOException {
        List<S3ExportReader.SourceJson> pages = new ArrayList<>();
        for (int page = 1; page <= 5; page++) {
            pages.add(read("members_page_" + page + ".json"));
        }
        if (schemas.enabled("v2")) pages.add(read("members_v2_overlap.json"));
        return new S3ExportReader.ExportSet(pages, read("recent_claims.json"), read("metadata.json"));
    }

    private S3ExportReader.SourceJson read(String name) throws IOException {
        try (InputStream input = getClass().getResourceAsStream("/demo/" + name)) {
            if (input == null) throw new IOException("Missing synthetic demo export");
            return new S3ExportReader.SourceJson("classpath:demo/" + name, mapper.readTree(input));
        }
    }
}
