/* Copyright (C) 2026 The Gesher Authors; SPDX-License-Identifier: Apache-2.0 */
package com.gesher.server;

import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.verify.domain.DomainVerificationUserState;
import android.os.UserHandle;
import android.text.TextUtils;
import android.util.Patterns;

import com.android.internal.pm.pkg.component.ParsedActivity;
import com.android.internal.pm.pkg.component.ParsedIntentInfo;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Android's app links (Android 12 and later) on a device without a domain verification
 * agent: a web link (an http or https ACTION_VIEW) opens in an app only for a domain the
 * user approved for it; otherwise it opens in a browser (the Windows default browser,
 * BrowserPackageSupport, or an installed one).
 *
 * <p>The user approves an app in the Control Center ({@link SpecialAccess}, where an app's
 * ACTION_APP_OPEN_BY_DEFAULT_SETTINGS request leads): its "open supported links" switch
 * selects every web domain the app declares (AOSP DomainVerificationCollector
 * .collectAllWebDomains), as Settings' "Open by default" page selects them, and takes
 * them from any other app that had selected them (AOSP revokeOtherUserSelectionsLocked);
 * turning it off clears the app's selections and disallows its link handling. The app
 * reads its state with DomainVerificationManager.getDomainVerificationUserState:
 * DOMAIN_STATE_SELECTED for a selected domain, DOMAIN_STATE_NONE otherwise. There is no
 * verifier, so no domain is DOMAIN_STATE_VERIFIED and an autoVerify filter is approved
 * only by the user, as on an AOSP device without one.
 *
 * <p>Resolution follows AOSP's CrossProfileIntentResolverEngine
 * .filterCandidatesWithDomainPreferredActivitiesLPrBody for one user without instant apps,
 * with DomainVerificationService.filterToApprovedApp and approvalLevelForDomainInternal
 * ({@link #filter}). Choices are bound to the installation ({@link PackageChoiceStore}):
 * an update keeps the selections it still declares, an uninstall drops them. Apps cannot
 * change them: AOSP requires UPDATE_DOMAIN_VERIFICATION_USER_SELECTION, which Gesher grants
 * no app; only the host shell's special access command writes them.
 */
final class LinkHandling {
    private static final int MAGIC = 0x474c4831; // GLH1
    /** AOSP DomainVerificationCollector: the domain name matcher, with a leading wildcard. */
    private static final Pattern DOMAIN_NAME_WITH_WILDCARD =
            Pattern.compile("(\\*\\.)?" + Patterns.DOMAIN_NAME.pattern());
    /** AOSP DomainVerificationCollector.MAX_DOMAINS_BYTE_SIZE. */
    private static final int MAX_DOMAINS_BYTE_SIZE = 1024 * 1024;

    /** One installation's link handling: what it declares and what the user selected. */
    record State(boolean linkHandlingAllowed, Set<String> domains, Set<String> selected) {
        /** The Control Center's switch: the app opens every web domain it declares. */
        boolean opensSupportedLinks() {
            return linkHandlingAllowed && !domains.isEmpty() && selected.containsAll(domains);
        }
    }

    private final PackageManagerService mPm;
    private final PackageChoiceStore mStore;

    /** Durable in {@code file}; in memory only when {@code file} is null. */
    LinkHandling(PackageManagerService pm, Path file) {
        mPm = pm;
        mStore = file == null ? new PackageChoiceStore() : new PackageChoiceStore(file, MAGIC);
    }

    /** AOSP DomainVerificationCollector.isValidHost. */
    private static boolean validHost(String host) {
        return !TextUtils.isEmpty(host) && DOMAIN_NAME_WITH_WILDCARD.matcher(host).matches();
    }

    /**
     * The web domains the package's activities declare: AOSP collectAllWebDomains
     * (collectDomainsInternal without autoVerify), whatever the target SDK: filters with
     * CATEGORY_DEFAULT that handle web URIs (VIEW, BROWSABLE and an http or https scheme),
     * their valid hosts, until the declarations reach 1 MiB.
     */
    static Set<String> webDomains(ApkPackage pkg) {
        Set<String> domains = new TreeSet<>();
        if (pkg == null || pkg.parsed == null) return domains;
        int totalSize = 0;
        for (ParsedActivity activity : pkg.parsed.getActivities()) {
            for (ParsedIntentInfo info : activity.getIntents()) {
                IntentFilter filter = info.getIntentFilter();
                if (!filter.hasCategory(Intent.CATEGORY_DEFAULT) || !filter.handlesWebUris(false)) {
                    continue;
                }
                int authorities = filter.countDataAuthorities();
                for (int index = 0; index < authorities; index++) {
                    String host = filter.getDataAuthority(index).getHost();
                    if (!validHost(host)) continue;
                    domains.add(host);
                    // AOSP DomainVerificationUtils.estimatedByteSizeOf.
                    totalSize += host.length() * 2 + 12;
                    if (totalSize >= MAX_DOMAINS_BYTE_SIZE) return domains;
                }
            }
        }
        return domains;
    }

    private boolean installed(ApkPackage pkg) {
        return pkg != null && mPm.get(pkg.packageName) == pkg && !mPm.isRemovalPending(pkg.packageName);
    }

    private static boolean current(ApkPackage pkg, PackageChoiceStore.Choice choice) {
        String owner = pkg.enabledStateOwner();
        return choice != null && owner != null && owner.equals(choice.owner());
    }

    private State state(ApkPackage pkg, Set<String> domains) {
        PackageChoiceStore.Choice choice = installed(pkg) ? mStore.get(pkg.packageName) : null;
        if (!current(pkg, choice)) return new State(true, domains, Set.of());
        // An update keeps only the selections it still declares (AOSP retainHosts).
        Set<String> selected = new TreeSet<>(choice.hosts());
        selected.retainAll(domains);
        return new State(choice.allowed(), domains, Collections.unmodifiableSet(selected));
    }

    /** The installation's link handling: AOSP's defaults (allowed, nothing selected) until the user decides. */
    State state(ApkPackage pkg) {
        return state(pkg, webDomains(pkg));
    }

    /**
     * The installation's domain set ID: stable for the installation, a new one after a
     * reinstall (AOSP gives a package a new domain set ID). Derived from the installation
     * owner without disclosing it; null without one.
     */
    static UUID domainSetId(ApkPackage pkg) {
        String owner = pkg == null ? null : pkg.enabledStateOwner();
        return owner == null ? null : UUID.nameUUIDFromBytes(
                ("gesher-domain-set:" + owner).getBytes(StandardCharsets.UTF_8));
    }

    /** Whether {@code id} is an installed package's domain set. */
    boolean hasDomainSet(UUID id) {
        if (id == null) return false;
        for (ApkPackage pkg : mPm.packages()) {
            if (installed(pkg) && id.equals(domainSetId(pkg))) return true;
        }
        return false;
    }

    /**
     * What DomainVerificationManager.getDomainVerificationUserState answers for an
     * installed package (AOSP DomainVerificationService.getDomainVerificationUserState):
     * each declared web domain SELECTED or NONE, and whether link handling is allowed.
     * Null for a package without an installation record.
     */
    DomainVerificationUserState userState(ApkPackage pkg) {
        UUID id = domainSetId(pkg);
        if (id == null || !installed(pkg)) return null;
        State state = state(pkg);
        Map<String, Integer> hostToState = new TreeMap<>();
        for (String domain : state.domains()) {
            hostToState.put(domain, state.selected().contains(domain)
                    ? DomainVerificationUserState.DOMAIN_STATE_SELECTED
                    : DomainVerificationUserState.DOMAIN_STATE_NONE);
        }
        return new DomainVerificationUserState(id, pkg.packageName, UserHandle.of(0),
                state.linkHandlingAllowed(), hostToState);
    }

    /**
     * The user's switch (Control Center). On: link handling allowed and every declared
     * domain selected, each taken from any other app whose selection approved it (AOSP
     * revokeOtherUserSelectionsLocked: without a verifier no app is approved above a
     * selection). Off: link handling disallowed and the selections cleared, as Settings'
     * "Open supported links" turned off with its domains unchecked. False, with nothing
     * written, when the package was replaced or is being removed meanwhile;
     * IllegalArgumentException when it declares no web domain; IllegalStateException when
     * the choice cannot be saved (nothing changes then).
     */
    boolean set(ApkPackage expected, boolean open) {
        synchronized (mPm) {
            if (!installed(expected)) return false;
            String owner = expected.enabledStateOwner();
            if (owner == null) return false;
            Set<String> domains = webDomains(expected);
            if (domains.isEmpty()) {
                throw new IllegalArgumentException(expected.packageName + " declares no web links");
            }
            Map<String, PackageChoiceStore.Choice> changes = stale();
            if (open) {
                Set<String> taken = new TreeSet<>(domains);
                taken.removeAll(state(expected, domains).selected());
                for (var row : mStore.snapshot().entrySet()) {
                    String name = row.getKey();
                    if (name.equals(expected.packageName) || changes.containsKey(name)) continue;
                    PackageChoiceStore.Choice other = row.getValue();
                    // Only a selection that approves the domain: link handling allowed.
                    if (!other.allowed()) continue;
                    Set<String> kept = new TreeSet<>(other.hosts());
                    if (kept.removeAll(taken)) {
                        changes.put(name, new PackageChoiceStore.Choice(other.owner(), true, kept));
                    }
                }
                changes.put(expected.packageName, new PackageChoiceStore.Choice(owner, true, domains));
            } else {
                changes.put(expected.packageName, new PackageChoiceStore.Choice(owner, false, Set.of()));
            }
            mStore.commit(changes);
        }
        return true;
    }

    /** Rows of packages since removed or reinstalled: reclaimed by the next commit. */
    private Map<String, PackageChoiceStore.Choice> stale() {
        Map<String, PackageChoiceStore.Choice> changes = new HashMap<>();
        for (var row : mStore.snapshot().entrySet()) {
            ApkPackage pkg = mPm.get(row.getKey());
            String owner = pkg == null ? null : pkg.enabledStateOwner();
            if (owner == null || !owner.equals(row.getValue().owner())) changes.put(row.getKey(), null);
        }
        return changes;
    }

    /**
     * AOSP DomainVerificationUtils.isDomainVerificationIntent: a web intent for a domain
     * name, with only the categories an app link has (BROWSABLE and DEFAULT, either
     * implied by the resolution's MATCH_DEFAULT_ONLY).
     */
    static boolean isDomainVerificationIntent(Intent intent, long flags) {
        if (!intent.isWebIntent()) return false;
        String host = intent.getData().getHost();
        if (TextUtils.isEmpty(host) || !Patterns.DOMAIN_NAME.matcher(host).matches()) return false;
        Set<String> categories = intent.getCategories();
        int count = categories == null ? 0 : categories.size();
        if (count > 2) return false;
        if (count == 2) {
            return intent.hasCategory(Intent.CATEGORY_DEFAULT)
                    && intent.hasCategory(Intent.CATEGORY_BROWSABLE);
        }
        boolean matchDefaultByFlags = (flags & PackageManager.MATCH_DEFAULT_ONLY) != 0;
        if (count == 0) return matchDefaultByFlags;
        if (intent.hasCategory(Intent.CATEGORY_BROWSABLE)) return matchDefaultByFlags;
        return intent.hasCategory(Intent.CATEGORY_DEFAULT);
    }

    /** AOSP approvalLevelForDomainInternal without a verifier: a selection, exact or by wildcard. */
    private boolean approves(ApkPackage pkg, String host) {
        State state = state(pkg);
        if (!state.linkHandlingAllowed()) return false;
        if (state.selected().contains(host)) return true;
        for (String domain : state.selected()) {
            if (domain.startsWith("*.") && host.endsWith(domain.substring(2))) return true;
        }
        return false;
    }

    /**
     * The activities a web intent resolves to (PackageManagerService.query, from AOSP's
     * filterCandidatesWithDomainPreferredActivitiesLPrBody). Applies to an intent with an
     * http or https URI that names no package or component and has more than one
     * candidate. Browsers (filters that handle every web URI) are kept apart. For an app
     * link (isDomainVerificationIntent), the approved apps' activities replace the
     * candidates (filterToApprovedApp: the approved package installed last, its last
     * declared match); without an approved app, only browsers remain. Other web intents
     * keep the apps, followed by the browsers. Gesher has no default browser role, so
     * every browser stays, in resolution order; with no browser, every candidate stays.
     */
    List<ResolveInfo> filter(Intent intent, long flags, List<ResolveInfo> candidates) {
        if (intent == null || intent.getPackage() != null || intent.getComponent() != null
                || !intent.hasWebURI() || candidates.size() <= 1) {
            return candidates;
        }
        List<ResolveInfo> browsers = new ArrayList<>();
        List<ResolveInfo> undefined = new ArrayList<>();
        for (ResolveInfo info : candidates) {
            (info.handleAllWebDataURI ? browsers : undefined).add(info);
        }
        if (undefined.isEmpty()) return candidates;
        List<ResolveInfo> result = new ArrayList<>();
        boolean includeBrowsers;
        if (!isDomainVerificationIntent(intent, flags)) {
            result.addAll(undefined);
            includeBrowsers = true;
        } else {
            List<ResolveInfo> approved = approved(intent.getData().getHost(), undefined);
            result.addAll(approved);
            includeBrowsers = approved.isEmpty();
        }
        if (includeBrowsers) {
            result.addAll(browsers);
            if (result.isEmpty()) result.addAll(candidates);
        }
        return result;
    }

    /** AOSP filterToApprovedApp with approval levels NONE and SELECTION only. */
    private List<ResolveInfo> approved(String host, List<ResolveInfo> infos) {
        List<ResolveInfo> approved = new ArrayList<>();
        Map<String, ApkPackage> packages = new HashMap<>();
        for (ResolveInfo info : infos) {
            // Only filters that can auto resolve (AOSP: those with CATEGORY_BROWSABLE).
            if (!info.isAutoResolutionAllowed() || info.activityInfo == null) continue;
            String name = info.activityInfo.packageName;
            ApkPackage pkg = mPm.get(name);
            if (!installed(pkg) || !approves(pkg, host)) continue;
            approved.add(info);
            packages.put(name, pkg);
        }
        if (approved.isEmpty()) return approved;
        // filterToLastFirstInstalled: the approved package installed most recently.
        String latest = null;
        long latestInstall = Long.MIN_VALUE;
        for (ResolveInfo info : approved) {
            ApkPackage pkg = packages.get(info.activityInfo.packageName);
            if (pkg.firstInstallTime() > latestInstall) {
                latestInstall = pkg.firstInstallTime();
                latest = pkg.packageName;
            }
        }
        // filterToLastDeclared: the package's last declared matching filter. A package's
        // matches come in declaration order (one per component), so that is its last one.
        ResolveInfo last = null;
        for (ResolveInfo info : approved) {
            if (info.activityInfo.packageName.equals(latest)) last = info;
        }
        List<ResolveInfo> result = new ArrayList<>(1);
        result.add(last);
        return result;
    }
}
