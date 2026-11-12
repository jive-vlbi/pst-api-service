package org.orph2020.pst.apiimpl.rest;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.oidc.Claim;
import io.quarkus.test.security.oidc.OidcSecurity;
import io.quarkus.test.security.oidc.UserInfo;
import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipInputStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
@TestSecurity(user = "pi", roles = "default-roles-orppst")
@OidcSecurity(claims = {
      @Claim(key = "email", value = "pi@unreal.not.email")
      ,@Claim(key = "sub", value = "bb0b065f-6dc3-4062-9b3e-525c1a1a9bec")
}, userinfo = {
      @UserInfo(key = "sub", value = "bb0b065f-6dc3-4062-9b3e-525c1a1a9bec")
})
public class StandardProposalImportTest {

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

    @Test
    void testImportStandardProposal() throws Exception {
        // the export is a zip containing proposal.json in the upstream 0.6.7 format
        byte[] zipBytes =
                given()
                        .when()
                        .get("proposals/" + proposalId + "/export-std")
                        .then()
                        .statusCode(200)
                        .extract().asByteArray();

        String stdJson;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            zip.getNextEntry();
            stdJson = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
        }

        given()
                .contentType(MediaType.APPLICATION_JSON)
                .body(stdJson)
                .when()
                .post("proposals/import-std")
                .then()
                .statusCode(200)
                .body("title", endsWith("(import)"))
                // the importing user is always made a PI
                .body("investigators.findAll { it.type == 'PI' }.size()",
                        greaterThanOrEqualTo(1));
    }
}
