/* Copyright (C) 2026 The Gesher Authors; SPDX-License-Identifier: Apache-2.0 */
package gesher.services;

import android.Manifest;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.verify.domain.DomainSet;
import android.content.pm.verify.domain.DomainVerificationManager;
import android.content.pm.verify.domain.DomainVerificationUserState;
import android.content.pm.verify.domain.IDomainVerificationManager;
import android.net.Uri;
import android.os.DeviceIdleManager;
import android.os.IBinder;
import android.os.IDeviceIdleController;
import android.os.PowerExemptionManager;
import android.os.UserHandle;
import com.android.internal.pm.parsing.pkg.PackageImpl;
import com.android.internal.pm.pkg.component.ParsedActivityImpl;
import com.android.internal.pm.pkg.component.ParsedIntentInfoImpl;
import com.android.internal.pm.pkg.component.ParsedUsesPermissionImpl;
import com.gesher.server.ApkPackage;
import com.gesher.server.BrowserPackageSupport;
import com.gesher.server.PackageManagerService;
import com.gesher.server.StandIn;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static gesher.services.ClipboardFixture.*;

/**
 * The Control Center's battery optimization and open-supported-links switches
 * (SpecialAccess settings: kinds) over the real PM, the production PowerAllowlist,
 * LinkHandling, DeviceIdleController and DomainVerificationService, read back through
 * Android's own PowerExemptionManager and DomainVerificationManager, and web link
 * resolution through PackageManagerService. Only APK metadata is a fixture.
 */
public final class BackgroundAndLinksAccessTest {
    private static int checks;
    private static final String POWER = "fixture.power.app", PLAIN = "fixture.power.plain";
    private static final String STORE = "fixture.links.store", OTHER = "fixture.links.other";
    private static final int POWER_UID = 12951, PLAIN_UID = 12952, STORE_UID = 12953, OTHER_UID = 12954;
    private static final String BATTERY = "settings:ignore_battery_optimizations";
    private static final String LINKS = "settings:open_supported_links";
    private static final Class<?>[] MEMBER = {ApkPackage.class};

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
    }
    private static void rejects(Class<? extends Throwable> expected, Checked work) throws Exception {
        try { work.run(); }
        catch (Throwable failure) {
            while (failure instanceof InvocationTargetException wrapped) failure = wrapped.getCause();
            if (expected.isInstance(failure)) { checks++; return; }
            throw new AssertionError("Expected " + expected.getSimpleName() + ", got " + failure, failure);
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }
    private static Object invokeStatic(Class<?> type, String name, Object... args) throws Exception {
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == args.length) {
                method.setAccessible(true);
                try { return method.invoke(null, args); }
                catch (InvocationTargetException e) {
                    if (e.getCause() instanceof Exception cause) throw cause;
                    throw e;
                }
            }
        }
        throw new NoSuchMethodException(name);
    }
    private static List<String> rows(PackageManagerService pm, String pkg) throws Exception {
        Class<?> access = type("SpecialAccess");
        return List.of((String[])invokeStatic(access, "rows", invokeStatic(access, "query", pm, pkg)));
    }
    private static String setAccess(PackageManagerService pm, String pkg, String op, boolean allow) throws Exception {
        Object entry = invokeStatic(type("SpecialAccess"), "set", pm, pkg, op, allow);
        Method row = entry.getClass().getDeclaredMethod("row"); row.setAccessible(true);
        return (String)row.invoke(entry);
    }

    /** A VIEW BROWSABLE DEFAULT filter for http and https on {@code hosts}. */
    private static ParsedIntentInfoImpl webFilter(String... hosts) {
        ParsedIntentInfoImpl info = new ParsedIntentInfoImpl();
        info.setHasDefault(true);
        IntentFilter filter = info.getIntentFilter();
        filter.addAction(Intent.ACTION_VIEW);
        filter.addCategory(Intent.CATEGORY_DEFAULT);
        filter.addCategory(Intent.CATEGORY_BROWSABLE);
        filter.addDataScheme("http");
        filter.addDataScheme("https");
        for (String host : hosts) filter.addDataAuthority(host, null);
        return info;
    }
    private static ParsedIntentInfoImpl marketFilter() {
        ParsedIntentInfoImpl info = new ParsedIntentInfoImpl();
        info.setHasDefault(true);
        IntentFilter filter = info.getIntentFilter();
        filter.addAction(Intent.ACTION_VIEW);
        filter.addCategory(Intent.CATEGORY_DEFAULT);
        filter.addCategory(Intent.CATEGORY_BROWSABLE);
        filter.addDataScheme("market");
        filter.addDataAuthority("details", null);
        return info;
    }
    private static ApkPackage linkApp(String name, int uid, byte certificate, long installed,
            String activityName, ParsedIntentInfoImpl... filters) throws Exception {
        ApkPackage app = pkg(name, uid, certificate);
        PackageImpl parsed = (PackageImpl)PackageImpl.forTesting(name, app.apkPath);
        parsed.setEnabled(true);
        parsed.setTargetSdkVersion(36);
        ParsedActivityImpl activity = new ParsedActivityImpl();
        activity.setPackageName(name);
        activity.setName(name + "." + activityName);
        activity.setEnabled(true);
        activity.setExported(true);
        activity.setProcessName(name);
        for (ParsedIntentInfoImpl filter : filters) activity.addIntent(filter);
        parsed.addActivity(activity);
        parsed.addAttribution(new com.android.internal.pm.pkg.component.ParsedAttributionImpl(
                "clipboard", 1, List.of()));
        parsed.hideAsFinal();
        set(app, "parsed", parsed);
        app.setInstallTimes(installed, installed);
        return app;
    }
    @SuppressWarnings("unchecked")
    private static List<ResolveInfo> query(PackageManagerService pm, Intent intent, long flags) {
        return pm.queryIntentActivities(intent, null, flags, 0).getList();
    }
    private static String resolved(PackageManagerService pm, Intent intent) {
        ResolveInfo info = pm.resolveIntent(intent, null, PackageManager.MATCH_DEFAULT_ONLY, 0);
        return info == null ? null : info.activityInfo.name;
    }
    private static List<String> names(List<ResolveInfo> infos) {
        return infos.stream().map(info -> info.activityInfo.name).toList();
    }
    private static Intent link(String url) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE);
    }

    public static int run() throws Exception {
        checks = 0;
        ApkPackage power = pkg(POWER, POWER_UID, (byte)21, Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
        ApkPackage plain = pkg(PLAIN, PLAIN_UID, (byte)22);
        ApkPackage store = linkApp(STORE, STORE_UID, (byte)23, 1000L, "Store",
                webFilter("play.google.com", "market.android.com"), marketFilter());
        ApkPackage other = linkApp(OTHER, OTHER_UID, (byte)24, 2000L, "Other", webFilter("play.google.com"));
        PackageManagerService pm = (PackageManagerService)make(PackageManagerService.class,
                new Class<?>[]{Collection.class, boolean.class}, List.of(power, plain, store, other), false);
        set(pm, "mPackageEventSender", (java.util.function.Consumer<Intent>)event -> { });

        powerAllowlist(pm, power, plain);
        links(pm, store, other, plain);
        return checks;
    }

    private static void powerAllowlist(PackageManagerService pm, ApkPackage power, ApkPackage plain) throws Exception {
        Object allowlist = call(pm, "powerAllowlist", new Class<?>[0]);
        Object implementation = make(type("DeviceIdleController"),
                new Class<?>[]{type("PowerAllowlist"), PackageManagerService.class, type("CallerIdentity")},
                allowlist, pm, null);
        StandIn.setStrict(true);
        IBinder binder;
        try {
            binder = StandIn.of(IDeviceIdleController.class, (IDeviceIdleController)implementation).asBinder();
        } finally {
            StandIn.setStrict(false);
        }
        IDeviceIdleController idle = IDeviceIdleController.Stub.asInterface(parcelTransport(binder));
        DeviceIdleManager idleManager = new DeviceIdleManager(null, idle);
        Context context = new ContextWrapper(null) {
            @Override public String getSystemServiceName(Class<?> c) {
                return c == DeviceIdleManager.class ? Context.DEVICE_IDLE_CONTROLLER : null;
            }
            @Override public Object getSystemService(String name) {
                return Context.DEVICE_IDLE_CONTROLLER.equals(name) ? idleManager : null;
            }
        };
        // PowerManager.isIgnoringBatteryOptimizations is PowerExemptionManager.isAllowListed(pkg, true).
        PowerExemptionManager exemptions = new PowerExemptionManager(context);
        Class<?> alarms = type("ExactAlarmAccess");

        check(rows(pm, POWER).equals(List.of(BATTERY + "\tdenied")),
                "An app asking to ignore battery optimizations has the switch, off: " + rows(pm, POWER));
        check(rows(pm, PLAIN).isEmpty(), "An app that does not ask has no switch");
        rejects(IllegalArgumentException.class, () -> setAccess(pm, PLAIN, BATTERY, true));
        check(!exemptions.isAllowListed(POWER, true) && !exemptions.isAllowListed(POWER, false),
                "Battery optimization applies until the user turns it off");
        check(idle.getUserPowerWhitelist().length == 0 && idle.getAppIdWhitelist().length == 0,
                "The user allowlist starts empty");
        check(!(Boolean)invokeStatic(alarms, "canSchedule", pm, power),
                "A target-36 app without exact-alarm permission cannot schedule exact alarms");

        check(setAccess(pm, POWER, BATTERY, true).equals(BATTERY + "\tallowed"), "Allowing answers the new state");
        check(exemptions.isAllowListed(POWER, true) && exemptions.isAllowListed(POWER, false),
                "isIgnoringBatteryOptimizations reads the user's choice through the real manager");
        check(!exemptions.isAllowListed(PLAIN, true), "Only the chosen app is exempt");
        check(List.of(idle.getUserPowerWhitelist()).equals(List.of(POWER))
                && List.of(idle.getFullPowerWhitelist()).equals(List.of(POWER))
                && List.of(idle.getFullPowerWhitelistExceptIdle()).equals(List.of(POWER))
                && idle.getSystemPowerWhitelist().length == 0, "The user and full allowlists name the app");
        int appId = UserHandle.getAppId(POWER_UID);
        check(idle.getAppIdWhitelist().length == 1 && idle.getAppIdWhitelist()[0] == appId
                && idle.getAppIdUserWhitelist()[0] == appId && idle.getAppIdWhitelistExceptIdle()[0] == appId
                && idle.getAppIdTempWhitelist().length == 0, "The app id arrays hold the app's id");
        check((Boolean)invokeStatic(alarms, "canSchedule", pm, power),
                "An allowlisted app is exempt from the exact-alarm permission (AOSP isAppOnWhitelist)");
        check(!(Boolean)invokeStatic(alarms, "canSchedule", pm, plain), "Another app is not exempt");
        check(rows(pm, POWER).equals(List.of(BATTERY + "\tallowed")), "The Control Center reads the choice back");

        // Apps still cannot administer the allowlist (DEVICE_POWER).
        rejects(SecurityException.class, () -> idle.addPowerSaveWhitelistApp(PLAIN));
        rejects(SecurityException.class, () -> idle.removePowerSaveWhitelistApp(POWER));
        check(!exemptions.isAllowListed(PLAIN, true) && exemptions.isAllowListed(POWER, true),
                "Refused administration changed nothing");

        // A replaced installation cannot be written; the current one keeps its choice.
        ApkPackage replaced = pkg(POWER, POWER_UID, (byte)21, Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
        check(!(Boolean)call(allowlist, "set", new Class<?>[]{ApkPackage.class, boolean.class}, replaced, false),
                "An obsolete package generation cannot write");
        check(exemptions.isAllowListed(POWER, true), "The refused write left the choice alone");
        check(!(Boolean)call(allowlist, "contains", MEMBER, replaced), "An unpublished generation is not a member");

        check(setAccess(pm, POWER, BATTERY, false).equals(BATTERY + "\tdenied"), "Denying answers the new state");
        check(!exemptions.isAllowListed(POWER, true) && idle.getUserPowerWhitelist().length == 0
                && idle.getAppIdWhitelist().length == 0, "Turning the switch back on battery optimization is read back");
        check(!(Boolean)invokeStatic(alarms, "canSchedule", pm, power), "The exact-alarm exemption ends with it");

        // Durable, and bound to the installation: a reinstall (a new owner) starts without it.
        Path directory = Files.createTempDirectory("gesher-power-allowlist-");
        Path file = directory.resolve("power-allowlist");
        try {
            Object durable = make(type("PowerAllowlist"), new Class<?>[]{PackageManagerService.class, Path.class}, pm, file);
            check((Boolean)call(durable, "set", new Class<?>[]{ApkPackage.class, boolean.class}, power, true),
                    "A durable allowlist accepts the user's choice");
            Object reopened = make(type("PowerAllowlist"), new Class<?>[]{PackageManagerService.class, Path.class}, pm, file);
            check((Boolean)call(reopened, "contains", MEMBER, power), "The choice survives a restart");
            Object enabledStore = get(power, "mEnabledStore");
            String owner = (String)call(power, "enabledStateOwner", new Class<?>[0]);
            Method attach = ApkPackage.class.getDeclaredMethod("attachEnabledState", type("PackageEnabledStore"), String.class);
            attach.setAccessible(true);
            attach.invoke(power, enabledStore, UUID.randomUUID().toString());
            try {
                check(!(Boolean)call(reopened, "contains", MEMBER, power), "Another installation does not inherit the choice");
            } finally {
                attach.invoke(power, enabledStore, owner);
            }
            check((Boolean)call(reopened, "contains", MEMBER, power), "The original installation still has it");
        } finally {
            File[] leftovers = directory.toFile().listFiles();
            if (leftovers != null) for (File leftover : leftovers) leftover.delete();
            directory.toFile().delete();
        }
    }

    private static void links(PackageManagerService pm, ApkPackage store, ApkPackage other,
            ApkPackage plain) throws Exception {
        Object implementation = make(type("DeviceServices$DomainVerificationService"),
                new Class<?>[]{PackageManagerService.class}, pm);
        IBinder binder;
        StandIn.setStrict(true);
        try {
            binder = StandIn.of(IDomainVerificationManager.class, (IDomainVerificationManager)implementation).asBinder();
        } finally {
            StandIn.setStrict(false);
        }
        // Every call crosses generated Binder parcels, user states included.
        IDomainVerificationManager service = IDomainVerificationManager.Stub.asInterface(parcelTransport(binder));
        DomainVerificationManager manager = new DomainVerificationManager(new ContextWrapper(null) {
            @Override public int getUserId() { return 0; }
        }, service);
        String browser = BrowserPackageSupport.ACTIVITY;
        String storeActivity = STORE + ".Store", otherActivity = OTHER + ".Other";
        Intent play = link("https://play.google.com/store/apps/details?id=fixture.target");
        Intent market = link("https://market.android.com/details?id=fixture.target");

        // Declared web domains only: the market: scheme is not a web link.
        check(rows(pm, STORE).equals(List.of(LINKS + "\tdenied")), "An app declaring web links has the switch, off: " + rows(pm, STORE));
        check(rows(pm, PLAIN).isEmpty(), "An app declaring no web link has no switch");
        rejects(IllegalArgumentException.class, () -> setAccess(pm, PLAIN, LINKS, true));
        DomainVerificationUserState state = manager.getDomainVerificationUserState(STORE);
        check(state != null && state.getPackageName().equals(STORE) && state.isLinkHandlingAllowed()
                && state.getHostToStateMap().equals(Map.of(
                        "play.google.com", DomainVerificationUserState.DOMAIN_STATE_NONE,
                        "market.android.com", DomainVerificationUserState.DOMAIN_STATE_NONE)),
                "Every declared domain starts unapproved: " + (state == null ? null : state.getHostToStateMap()));
        check(manager.getDomainVerificationUserState(PLAIN).getHostToStateMap().isEmpty(),
                "An installed app without web links has an empty record");
        check(manager.getDomainVerificationUserState("android") == null, "The platform has no record");

        // Unapproved app links open in the browser (Android 12+); other web intents keep the apps.
        check(names(query(pm, play, PackageManager.MATCH_DEFAULT_ONLY)).equals(List.of(browser)),
                "An unapproved app link resolves to the browser: " + names(query(pm, play, PackageManager.MATCH_DEFAULT_ONLY)));
        check(browser.equals(resolved(pm, play)), "Starting an unapproved app link opens the browser");
        List<String> all = names(query(pm, play, 0));
        check(all.size() == 3 && all.contains(storeActivity) && all.contains(otherActivity)
                && all.get(2).equals(browser), "Without MATCH_DEFAULT_ONLY a BROWSABLE query is no app link: " + all);
        check(storeActivity.equals(resolved(pm, new Intent(play).setPackage(STORE))),
                "A link addressed to a package is not filtered");
        check(names(query(pm, link("https://unrelated.example/"), PackageManager.MATCH_DEFAULT_ONLY)).equals(List.of(browser)),
                "A link no app declares opens in the browser");

        // On: every declared domain selected, read back by the app and followed by resolution.
        check(setAccess(pm, STORE, LINKS, true).equals(LINKS + "\tallowed"), "Allowing answers the new state");
        state = manager.getDomainVerificationUserState(STORE);
        check(state.isLinkHandlingAllowed() && state.getHostToStateMap().equals(Map.of(
                "play.google.com", DomainVerificationUserState.DOMAIN_STATE_SELECTED,
                "market.android.com", DomainVerificationUserState.DOMAIN_STATE_SELECTED)),
                "Both domains read SELECTED: " + state.getHostToStateMap());
        check(names(query(pm, play, PackageManager.MATCH_DEFAULT_ONLY)).equals(List.of(storeActivity)),
                "An approved app replaces the browser for its domain");
        check(storeActivity.equals(resolved(pm, play)) && storeActivity.equals(resolved(pm, market)),
                "Both declared domains open in the approved app");
        check(storeActivity.equals(resolved(pm, new Intent(Intent.ACTION_VIEW,
                Uri.parse("https://play.google.com/store")))), "A link without categories is an app link too");
        check(browser.equals(resolved(pm, link("https://unrelated.example/"))), "Other domains still open in the browser");

        // Another app's selection takes the shared domain (AOSP revokeOtherUserSelections).
        check(setAccess(pm, OTHER, LINKS, true).equals(LINKS + "\tallowed"), "A second app can be approved");
        state = manager.getDomainVerificationUserState(STORE);
        check(state.getHostToStateMap().get("play.google.com") == DomainVerificationUserState.DOMAIN_STATE_NONE
                && state.getHostToStateMap().get("market.android.com") == DomainVerificationUserState.DOMAIN_STATE_SELECTED,
                "The shared domain moved to the newly approved app: " + state.getHostToStateMap());
        check(rows(pm, STORE).equals(List.of(LINKS + "\tdenied")), "A partly taken app no longer opens all its links");
        check(otherActivity.equals(resolved(pm, play)) && storeActivity.equals(resolved(pm, market)),
                "Each domain opens in the app approved for it");

        // Off: link handling disallowed, selections cleared, links back to the browser.
        check(setAccess(pm, STORE, LINKS, false).equals(LINKS + "\tdenied"), "Denying answers the new state");
        state = manager.getDomainVerificationUserState(STORE);
        check(!state.isLinkHandlingAllowed() && state.getHostToStateMap().values().stream()
                .allMatch(value -> value == DomainVerificationUserState.DOMAIN_STATE_NONE), "Off reads back as unapproved");
        check(browser.equals(resolved(pm, market)) && otherActivity.equals(resolved(pm, play)),
                "The disallowed app's links open in the browser; the other app keeps its own");

        // Apps cannot approve themselves: the user decides in the Control Center.
        UUID id = manager.getDomainVerificationUserState(STORE).getIdentifier();
        check(id.equals(manager.getDomainVerificationUserState(STORE).getIdentifier()), "The domain set ID is stable");
        rejects(SecurityException.class, () -> manager.setDomainVerificationUserSelection(id, Set.of("market.android.com"), true));
        rejects(SecurityException.class, () -> service.setDomainVerificationUserSelection(id.toString(),
                new DomainSet(Set.of("market.android.com")), true, 0));
        rejects(SecurityException.class, () -> manager.setDomainVerificationLinkHandlingAllowed(STORE, true));
        check(manager.setDomainVerificationUserSelection(UUID.randomUUID(), Set.of("market.android.com"), true)
                == DomainVerificationManager.ERROR_DOMAIN_SET_ID_INVALID, "An unknown ID stays invalid");
        check(browser.equals(resolved(pm, market)), "Refused writes changed nothing");

        // A replaced installation cannot be written.
        ApkPackage replaced = linkApp(STORE, STORE_UID, (byte)23, 1000L, "Store", webFilter("market.android.com"));
        Object links = call(pm, "linkHandling", new Class<?>[0]);
        check(!(Boolean)call(links, "set", new Class<?>[]{ApkPackage.class, boolean.class}, replaced, true),
                "An obsolete package generation cannot write");
        check(browser.equals(resolved(pm, market)), "The refused write left the choice alone");
    }

    public static void main(String[] args) throws Exception {
        System.out.println("BackgroundAndLinksAccessTest all passed: " + run() + " checks");
    }
}
