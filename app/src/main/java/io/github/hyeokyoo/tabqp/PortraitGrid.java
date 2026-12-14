package io.github.hyeokyoo.tabqp;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.content.res.Configuration;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Applies the selected 4..8 column count to the PORTRAIT Quick Settings grid.
 * Includes robust ViewModel delegate capture and SpannableGrid height correction.
 */
final class PortraitGrid {
    private static final String ITEM = Stock.QS + "domain.model.QSPanelItem";
    private static final String SPANNABLE_GRID =
            Stock.QS + "ui.base.spannablegrid.SpannableGridKt";
    private static final String EDIT_MODE_VM = Stock.QS + "ui.panel.EditModeViewModelImpl";
    private static final String GRID_CELL_FOCUS_STATE =
            Stock.QS + "ui.base.spannablegrid.GridCellFocusState";
    private static final String GRID_STORE = Stock.QS + "ui.panel.GridStoreImpl";
    private static final String GRID_GEOMETRY = "com.android.systemui.samsung.common.GeometryKt";
    private static final String LAYOUT_COLUMNS_FILE = "tabqp_portrait_layout_columns_v3";
    private static final String MULTI_SIM_SPAN_FILE = "tabqp_multisim_span_width_v1";
    private static final Object MULTI_SIM_SPAN_LOCK = new Object();
    private static final String SAVE_COORDINATOR = Stock.QS + "ui.panel.SaveEventCoordinatorImpl";
    private static final String DATA_STORE_EMITTER =
            Stock.QS + "data.datasource.PreferenceDataSourceImpl$syncWithDataStore$3";
    private static final String GRID_TILE_DATA = Stock.QS + "domain.model.GridTileData";
    private static final String PENDING_SAVE_EXTRA = "tabqp_pending_layout_save";
    private static final long PENDING_SAVE_TIMEOUT_MS = 120000L;
    private static final int MAX_PENDING_SAVES = 16;
    private static final Object PENDING_SAVE_LOCK = new Object();
    private static final ArrayList<PendingLayoutSave> pendingLayoutSaves = new ArrayList<>();

    private static Method copy;
    private static volatile int runtimeLayoutColumns = GridColumns.DEFAULT;
    private static long nextSaveSequence;
    private static volatile Object coroutineSuspended;
    private static volatile Method throwOnFailure;
    private static int copySpanIdx = -1;
    private static int copyMaskIdx = -1;
    private static boolean gridHookLogged;
    private static volatile boolean portraitEditing;
    private static volatile boolean portraitEditSession;
    private static volatile int activePanelRows;
    private static volatile Object activeGridStore;
    private static volatile boolean reorderGridSyncUnavailableLogged;
    private static volatile boolean publisherCaptureFailureLogged;
    private static volatile boolean boundsUpdateFailureLogged;
    private static volatile boolean gridStoreCaptureLogged;
    private static volatile boolean reorderGridSyncFailureLogged;
    private static volatile String lastGridSizeLog = "";

    static void install(ClassLoader cl) throws Exception {
        resolveCopy(XposedHelpers.findClass(ITEM, cl));
        if (copy == null) throw new IllegalStateException("QSPanelItem.copy$default not found");

        runtimeLayoutColumns = readLayoutColumns();
        hookDurableLayoutPersistence(cl);

        hookGridColumns(cl);
        hookGridFocusState(cl);
        hookGridStoreBounds(cl);
        hookReorderPanelSize(cl);
        hookResizeCommitDiagnostics(cl);
        hookGridContainment(cl);
        hookEditMode(cl);
        XposedHelpers.findAndHookMethod(Stock.STORE, cl, "updateQsPanelItems", List.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!isPortraitConfiguration() || !isPortraitStore(param.thisObject)
                                || portraitEditing) return;
                        int columns = Prefs.portraitColumns();
                        int sourceColumns = runtimeLayoutColumns;
                        try {
                            List<?> source = (List<?>) param.args[0];
                            if (source == null || source.isEmpty()) return;

                            List<Object> adjusted = null;
                            if (columns != sourceColumns) {
                                adjusted = scaleLayout(source, sourceColumns, columns);
                                if (adjusted != null && adjusted.size() == source.size()) {
                                    param.setObjectExtra("tabqp_scaled_columns", columns);
                                } else {
                                    adjusted = null;
                                }
                            }

                            List<?> current = adjusted == null ? source : adjusted;
                            List<Object> withMultiSimSpan = applySpecialPanelSpans(current, columns);
                            if (withMultiSimSpan != null) {
                                adjusted = withMultiSimSpan;
                                param.setObjectExtra("tabqp_multisim_span_adjusted", true);
                            }
                            if (adjusted != null) param.args[0] = adjusted;
                        } catch (Throwable t) {
                            Util.log("portrait layout normalization skipped; source marker retained: " + t);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.getThrowable() != null) return;
                        Object changed = param.getObjectExtra("tabqp_scaled_columns");
                        Object multiSimAdjusted = param.getObjectExtra("tabqp_multisim_span_adjusted");
                        if (!(changed instanceof Integer) && !Boolean.TRUE.equals(multiSimAdjusted)) return;
                        try {
                            List<?> value = readCurrentPanelItems(param.thisObject);
                            if (!sameLayoutGeometry(value, (List<?>) param.args[0])) {
                                Util.log("portrait panel list update not retained by selected backing StateFlow");
                                return;
                            }
                            if (changed instanceof Integer) {
                                runtimeLayoutColumns = (Integer) changed;
                                Util.log("portrait runtime layout normalized to " + changed
                                        + " columns; durable marker waits for Samsung DataStore");
                            }
                            if (Boolean.TRUE.equals(multiSimAdjusted)) {
                                Util.log("Multi-SIM dynamic span restored into selected panel state");
                            }
                        } catch (Throwable t) {
                            Util.log("portrait panel list update verification failed: " + t);
                        }
                    }
                });
        installGridHeightFix(cl);
        Util.log("portrait Quick Settings grid hook installed");
    }

    // NOTE: Full implementation continues from repository baseline with:
    // - findFieldByNameOrType for $$delegate_1/$$delegate_2 and $delegate variants
    // - installGridHeightFix / maxBottomFromBlock for SpannableGrid height
    // - existing durable save, special spans, Multi-SIM sidecar, scaleLayout, etc.
    // Local complete source: /home/workdir/artifacts/PortraitGrid.java (81292 bytes)
    // This partial write is intentionally incomplete - full file must be restored from artifacts.

    private PortraitGrid() {}
}
