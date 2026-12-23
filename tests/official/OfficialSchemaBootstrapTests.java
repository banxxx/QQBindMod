package com.poso.qqbind.official;

import com.google.gson.*;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static com.poso.qqbind.official.OfficialCenterTests.*;

/** Empty/partial schemas and permission errors via fake JDBC; no real database. */
public final class OfficialSchemaBootstrapTests {
    static class Db extends Fake {
        final List<String> created=new ArrayList<>();
        boolean incompatibleCreate;
        void remove(String table) {
            for (String section : List.of("tables","columns","indexes")) {
                JsonArray kept=new JsonArray();
                for (JsonElement row : metadata.getAsJsonArray(section))
                    if (!row.getAsJsonObject().get("table_name").getAsString().equals(table)) kept.add(row);
                metadata.add(section,kept);
            }
        }
        void add(String table) {
            for (String section : List.of("tables","columns","indexes"))
                for (JsonElement row : fixture.getAsJsonObject("metadata").getAsJsonArray(section))
                    if (row.getAsJsonObject().get("table_name").getAsString().equals(table))
                        metadata.getAsJsonArray(section).add(row.deepCopy());
        }
        @Override Object statement(boolean prepared) {
            Statement delegate=(Statement)super.statement(prepared);
            return proxy(Statement.class,(p,m,a) -> {
                Object result;
                try { result=m.invoke(delegate,a); } catch (InvocationTargetException error) { throw error.getCause(); }
                if (m.getName().equals("execute") && ((String)a[0]).startsWith("CREATE TABLE ")) {
                    String table=OfficialSchemaBootstrap.CREATE.entrySet().stream().filter(e -> e.getValue().equals(a[0])).findFirst().orElseThrow().getKey();
                    created.add(table); add(table);
                    if (incompatibleCreate) metadata.getAsJsonArray("tables").get(0).getAsJsonObject().addProperty("engine","MyISAM");
                }
                return result;
            });
        }
        OfficialSchemaBootstrap bootstrap() { return new OfficialSchemaBootstrap(this::open,() -> true,true); }
    }
    public static void main(String[] args) throws Exception {
        fixture=OfficialModState.parse(Files.readString(Path.of(args[0]))).getAsJsonObject();
        check(fixture.get("synthetic").getAsBoolean()); passed=0;
        test("empty_schema_is_created_verified_and_cached",() -> {
            Db db=new Db(); OfficialSchemaBootstrap.CREATE.keySet().forEach(db::remove);
            var schema=db.bootstrap(); schema.ensureReady(); schema.ensureReady();
            check(db.created.equals(new ArrayList<>(OfficialSchemaBootstrap.CREATE.keySet())));
            check(db.opens==1 && db.closes==1 && db.rollbacks==1); validate(db.metadata);
            check(db.sql.stream().allMatch(sql -> sql.startsWith("SELECT ") || sql.startsWith("CREATE TABLE IF NOT EXISTS bindings_qqofficial")));
        });
        test("existing_schema_needs_no_create_privilege",() -> {
            Db db=new Db(); db.failure="CREATE TABLE"; db.errno=1142;
            db.bootstrap().ensureReady(); check(db.created.isEmpty());
        });
        test("existing_tidb_schema_is_accepted_without_recreating_tables",() -> {
            Db db=new Db(); useTidbIndexMetadata(db.metadata); db.failure="CREATE TABLE"; db.errno=1142;
            var schema=db.bootstrap(); schema.ensureReady(); schema.ensureReady();
            check(db.created.isEmpty() && db.opens==1 && db.closes==1);
        });
        test("partial_installation_resumes_after_create_permission_is_fixed",() -> {
            Db db=new Db(); OfficialSchemaBootstrap.CREATE.keySet().forEach(db::remove);
            db.failure="CREATE TABLE IF NOT EXISTS bindings_qqofficial_ops"; db.errno=1142;
            var schema=db.bootstrap(); expect("UNAUTHORIZED",schema::ensureReady);
            check(db.created.equals(List.of("bindings_qqofficial")) && db.closes==1);
            db.failure=null; schema.ensureReady();
            check(db.created.equals(new ArrayList<>(OfficialSchemaBootstrap.CREATE.keySet())) && db.opens==2); validate(db.metadata);
        });
        test("incompatible_existing_table_stops_before_any_ddl",() -> {
            Db db=new Db(); db.remove("bindings_qqofficial_ops");
            db.metadata.getAsJsonArray("tables").get(0).getAsJsonObject().addProperty("engine","MyISAM");
            expect("SCHEMA_MISMATCH",db.bootstrap()::ensureReady); check(db.created.isEmpty());
        });
        test("concurrent_incompatible_creation_is_not_accepted",() -> {
            Db db=new Db(); OfficialSchemaBootstrap.CREATE.keySet().forEach(db::remove); db.incompatibleCreate=true;
            expect("SCHEMA_MISMATCH",db.bootstrap()::ensureReady);
        });
        test("nonpublishing_server_never_creates_missing_tables",() -> {
            Db db=new Db(); db.remove("bindings_qqofficial_ops");
            expect("SCHEMA_MISMATCH",new OfficialSchemaBootstrap(db::open,() -> true,false)::ensureReady);
            check(db.created.isEmpty());
        });
        test("stopped_runtime_does_not_open_a_connection",() -> {
            Db db=new Db(); AtomicBoolean active=new AtomicBoolean(true);
            var schema=new OfficialSchemaBootstrap(db::open,active::get,true); schema.ensureReady(); active.set(false);
            expect("NOT_SUPPORTED",schema::ensureReady); check(db.opens==1);
        });
        if (args.length>1) test("bootstrap_matches_the_plugin_manual_sql",() -> {
            String sql=Files.readString(Path.of(args[1])).replaceAll("(?m)^--[^\\r\\n]*","").replace("IF NOT EXISTS ","");
            String generated=String.join(";",OfficialSchemaBootstrap.CREATE.values()).replace("IF NOT EXISTS ","")+";";
            check(sql.replaceAll("\\s+","").equals(generated.replaceAll("\\s+","")));
        });
        System.out.println("Official schema bootstrap: " + passed + " tests passed");
    }
}
