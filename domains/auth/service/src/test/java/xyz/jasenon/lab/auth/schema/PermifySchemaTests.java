package xyz.jasenon.lab.auth.schema;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PermifySchemaTests {

    @Test
    void labSystemV2SchemaDefinesFlattenedApplicationRolesAndLaboratoryScope() throws IOException {
        String schema = Files.readString(schemaPath("lab-system-v2.perm"));

        assertTrue(schema.contains("entity app"));
        assertTrue(schema.contains("relation super_admin @user"));
        assertTrue(schema.contains("relation user_manager @user"));
        assertTrue(schema.contains("relation laboratory_manager @user"));
        assertTrue(schema.contains("action create_user = user_manager or super_admin"));
        assertTrue(schema.contains("action list_user_permissions = user_manager or super_admin"));
        assertTrue(schema.contains("action view_timetable = edu_timetable_manager or edu_timetable_viewer or super_admin"));
        assertTrue(schema.contains("action manage_laboratory = laboratory_manager or super_admin"));
        assertTrue(schema.contains("entity laboratory"));
        assertTrue(schema.contains("relation owner @user"));
        assertTrue(schema.contains("relation manager @user"));
        assertTrue(schema.contains("relation viewer @user"));
        assertTrue(schema.contains("permission can_view = app.super_admin or owner or manager or viewer"));
        assertTrue(schema.contains("action laboratory_manage = app.super_admin or owner or manager"));
        assertFalse(schema.contains("view_timetable = edu_timetable_manager or edu_semester_viewer"));
    }

    private Path schemaPath(String fileName) {
        Path modulePath = Path.of("schema", fileName);
        if (Files.exists(modulePath)) {
            return modulePath;
        }
        return Path.of("auth", "schema", fileName);
    }
}
