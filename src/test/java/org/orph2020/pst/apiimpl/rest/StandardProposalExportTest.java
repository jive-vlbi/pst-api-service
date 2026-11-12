package org.orph2020.pst.apiimpl.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.oidc.Claim;
import io.quarkus.test.security.oidc.OidcSecurity;
import io.quarkus.test.security.oidc.UserInfo;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestSecurity(user = "pi", roles = "default-roles-orppst")
@OidcSecurity(claims = {
      @Claim(key = "email", value = "pi@unreal.not.email")
      ,@Claim(key = "sub", value = "bb0b065f-6dc3-4062-9b3e-525c1a1a9bec")
}, userinfo = {
      @UserInfo(key = "sub", value = "bb0b065f-6dc3-4062-9b3e-525c1a1a9bec")
})
public class StandardProposalExportTest {

    @Inject
    protected ObjectMapper mapper;

    private Integer proposalId;

    @BeforeEach
    void setup() {
        proposalId = given()
                .when()
                .get("proposals")
                .then()
                .statusCode(200)
                .body(
                        "$.size()", greaterThanOrEqualTo(1)
                )
                .extract().jsonPath().getInt("[0].code");
    }

    private static JsonSchema upstreamSchema() throws Exception {
        JsonSchemaFactory factory = JsonSchemaFactory
                .builder(JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012))
                // the schema refers to the imported models via absolute URIs - map them to test resources
                .schemaMappers(sm -> sm.mapPrefix("https://ivoa.net/dm/", "classpath:/stdmodel/"))
                .build();
        try (InputStream in = StandardProposalExportTest.class
                .getResourceAsStream("/stdmodel/proposaldm.vo-dml.json")) {
            return factory.getSchema(in);
        }
    }

    @Test
    void testExportStandardProposal() throws Exception {
        byte[] zipBytes =
                given()
                        .when()
                        .get("proposals/" + proposalId + "/export-std")
                        .then()
                        .statusCode(200)
                        .extract().asByteArray();

        // the export is a zip containing a single proposal.json entry
        String json;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry = zip.getNextEntry();
            assertNotNull(entry, "zip file has no entries");
            assertEquals("proposal.json", entry.getName());
            json = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
            assertNull(zip.getNextEntry(), "zip file has unexpected extra entries");
        }

        JsonNode proposalNode = mapper.readTree(json);

        // validate the proposal as content of the model document
        ObjectNode doc = mapper.createObjectNode();
        ObjectNode pm = doc.putObject("ProposalModel");
        pm.withArray("content").add(proposalNode);

        Set<ValidationMessage> errors = upstreamSchema().validate(doc);
        assertTrue(errors.isEmpty(),
                "exported proposal does not conform to upstream 0.6.7 schema: " + errors);
    }
}
