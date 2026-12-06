package net.coreprotect.integration;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.ConsumerWriteBatch.ReferenceKind;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.Lookup;
import net.coreprotect.database.RelationalConsumerWriteBatch;
import net.coreprotect.database.TablePrefix;
import top.minesunshineone.hyperprotect.database.postgres.PostgresCopyWriteBatch;
import top.minesunshineone.hyperprotect.database.postgres.PostgresHiLoSequence;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;
import net.coreprotect.database.statement.BlockStatement;
import net.coreprotect.database.statement.ContainerStatement;
import net.coreprotect.database.statement.ItemStatement;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineFurnitureData;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.utility.serialize.ItemMetaHandler;

@Tag("integration")
class CraftEngineDatabaseIntegrationTest {
    private static Connection open(DatabaseType dialect) throws Exception {
        if (!dialect.isMySQL()) {
            return PostgresTimescaleIntegrationTest.openConnection();
        }
        // Dedicated test server/account with CREATE/DROP rights for disposable hp_ce_* databases.
        String url = System.getenv("HYPERPROTECT_MYSQL_INTEGRATION_URL");
        assumeTrue(url != null && !url.isBlank());
        return DriverManager.getConnection(url, System.getenv("HYPERPROTECT_MYSQL_INTEGRATION_USER"),
                System.getenv("HYPERPROTECT_MYSQL_INTEGRATION_PASSWORD"));
    }

    @ParameterizedTest
    @EnumSource(DatabaseType.class)
    void craftEnginePayloadsSurviveMixedBatchAndLookup(DatabaseType dialect) throws Exception {
        String prefix = TablePrefix.DEFAULT.raw();
        String schema = "hp_ce_" + UUID.randomUUID().toString().replace("-", "");
        String chair = "pack:chairs/oak";
        String item = "pack:ruby";
        String marker = CraftEngineFurnitureData.encode(chair, "wall", -1.5, 64, 2.5, 90, -15);
        byte[] binary = {0, (byte) 0xff, 42, 0};
        var itemMeta = List.of(List.of(Map.of(ItemMetaHandler.KEY_CE_ID, item, ItemMetaHandler.KEY_RAW_ITEM, binary)));
        try (Connection conn = open(dialect); Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA " + schema);
            String previousPrefix = ConfigHandler.prefix;
            DatabaseType previousType = ConfigHandler.databaseType;
            try {
                ConfigHandler.prefix = "unrelated_"; // do not publish synthetic mappings into shared caches

                if (dialect.isMySQL()) {
                    st.execute("USE " + schema);
                    Database.createDatabaseTables(prefix, true, conn, dialect, false, true);
                }
                else {
                    st.execute("SET search_path TO " + schema + ",public");
                    assertEquals(dialect, PostgresSchema.initialize(conn, prefix, dialect, PostgresSchema.SchemaOptions.defaults(true)).effectiveMode());
                }
                int now = (int) (System.currentTimeMillis() / 1000L);
                try (ConsumerWriteBatch batch = dialect.isMySQL() ? new RelationalConsumerWriteBatch(conn, dialect, TablePrefix.of(prefix))
                        : new PostgresCopyWriteBatch(conn, dialect, prefix, new PostgresHiLoSequence(), 1000, 2)) {
                    batch.begin();
                    int actor = batch.resolveUserId("Tester", null);
                    batch.addReference(ReferenceKind.MATERIAL, 0, 32768, chair);
                    batch.addReference(ReferenceKind.MATERIAL, 1, 2147483647, item);
                    for (int i = 0; i < 2; i++) {
                        assertTrue(BlockStatement.insertChecked(batch, i, now, actor, 1, i, 64, -2, 32768, 0,
                                CraftEngineFurnitureData.wrapPdcMeta(binary), marker, i, 0));
                        ContainerStatement.insert(batch, i, now, actor, 1, i, 64, -2, 2147483647, 0, 5, itemMeta, i, 0);
                    }
                    ContainerStatement.insert(batch, 2, now, actor, 1, 4, 64, -2, 32768, 0, 1, null, 1, 0);
                    ItemStatement.insert(batch, 0, now, actor, 1, 0, 64, -2, 2147483647, itemMeta, 5, 2);
                    assertTrue(batch.commit());
                }
                for (String table : List.of("block", "item", "container")) {
                    boolean block = table.equals("block");
                    String fields = block ? "e.meta,e.blockdata" : table.equals("item") ? "e.data,e.amount" : "e.metadata,e.amount";
                    try (PreparedStatement query = conn.prepareStatement("SELECT " + fields + " FROM " + TablePrefix.DEFAULT.readTable(table, dialect)
                            + " e JOIN " + prefix + "material_map m ON m.id=e.type WHERE m.material=?")) {
                        query.setString(1, block ? chair : item);
                        try (ResultSet rows = query.executeQuery()) {
                            int count = 0;
                            while (rows.next()) {
                                var meta = BlockStatement.deserializeMetadata(rows.getBytes(1));
                                if (block) {
                                    assertArrayEquals(binary, CraftEngineFurnitureData.extractPdcMeta(meta));
                                    assertEquals(marker, new String(rows.getBytes(2), StandardCharsets.UTF_8));
                                }
                                else {
                                    var entry = (Map<?, ?>) ((List<?>) meta.getFirst()).getFirst();
                                    assertEquals(item, entry.get(ItemMetaHandler.KEY_CE_ID));
                                    assertArrayEquals(binary, (byte[]) entry.get(ItemMetaHandler.KEY_RAW_ITEM));
                                    assertEquals(5, rows.getInt(2));
                                }
                                count++;
                            }
                            assertEquals(table.equals("item") ? 1 : 2, count);
                        }
                    }
                }
                ConfigHandler.prefix = prefix;
                ConfigHandler.databaseType = dialect;
                Integer previousId = ConfigHandler.materials.put(item, 2147483647);
                try {
                    var page = Lookup.detailPage(st, null, List.of(), List.of("#global"), List.of(item), Map.of(),
                            List.of(), List.of(LookupActions.CONTAINER), EntityActionFilter.DEFAULT, List.of(),
                            EntityLookupContext.legacy(Set.of(), Set.of()), null, null, new Long[5],
                            0, 0, 0, 20, false, null, LookupRollbackState.ANY, null, 0, 1);
                    assertEquals(2, page.getRows().size());
                    for (String[] row : page.getRows()) {
                        assertEquals("2147483647", row[5]);
                        var meta = BlockStatement.deserializeMetadata(row[11].getBytes(StandardCharsets.ISO_8859_1));
                        var entry = (Map<?, ?>) ((List<?>) meta.getFirst()).getFirst();
                        assertArrayEquals(binary, (byte[]) entry.get(ItemMetaHandler.KEY_RAW_ITEM));
                    }
                }
                finally {
                    if (previousId == null) ConfigHandler.materials.remove(item);
                    else ConfigHandler.materials.put(item, previousId);
                }
            }
            finally {
                ConfigHandler.prefix = previousPrefix;
                ConfigHandler.databaseType = previousType;
                st.execute("DROP SCHEMA " + schema + (dialect.isMySQL() ? "" : " CASCADE"));
            }
        }
    }

}
