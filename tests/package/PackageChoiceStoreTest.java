/* Copyright (C) 2026 The Gesher Authors; SPDX-License-Identifier: Apache-2.0 */
package com.gesher.server;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The exact production store over real files: round trips, rejected writes, damaged files. */
public final class PackageChoiceStoreTest {
    private static final int MAGIC = 0x47504331;
    private static int checks;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private interface Action { void run() throws Exception; }

    private static void rejects(Class<? extends Throwable> type, Action action, String message) throws Exception {
        try {
            action.run();
        } catch (Throwable failure) {
            if (!type.isInstance(failure)) throw new AssertionError(message + ": " + failure, failure);
            checks++;
            return;
        }
        throw new AssertionError(message + ": accepted");
    }

    private static PackageChoiceStore.Choice choice(String owner, boolean allowed, String... hosts) {
        return new PackageChoiceStore.Choice(owner, allowed, Set.of(hosts));
    }

    private static void noTemporaryFiles(Path directory, String message) throws Exception {
        try (var children = Files.list(directory)) {
            check(children.noneMatch(p -> p.getFileName().toString().startsWith("package-choices-")),
                    message + ": temporary file left behind");
        }
    }

    /** A damaged file grants nothing and is replaced by the next commit. */
    private static void damaged(Path file, byte[] bytes, String message) throws Exception {
        Files.write(file, bytes);
        PackageChoiceStore store = new PackageChoiceStore(file, MAGIC);
        check(store.snapshot().isEmpty(), message + ": a damaged file granted something");
        String owner = UUID.randomUUID().toString();
        store.commit(Map.of("fixture.repaired", choice(owner, true)));
        check(new PackageChoiceStore(file, MAGIC).get("fixture.repaired").equals(choice(owner, true)),
                message + ": the next commit did not replace the damaged file");
    }

    private static byte[] encode(int magic, int count, Action body) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(magic);
        out.writeInt(count);
        CURRENT = out;
        body.run();
        out.flush();
        return bytes.toByteArray();
    }

    private static DataOutputStream CURRENT;

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Files.createDirectories(root);
        Path file = root.resolve("choices");
        String first = UUID.randomUUID().toString(), second = UUID.randomUUID().toString();

        // Values: canonical owners, bounded printable hosts, unmodifiable sorted copies.
        rejects(IllegalArgumentException.class, () -> choice("not-a-uuid", true), "non-UUID owner");
        rejects(IllegalArgumentException.class, () -> choice(first.toUpperCase(), true), "non-canonical owner");
        rejects(IllegalArgumentException.class, () -> choice(null, true), "null owner");
        rejects(IllegalArgumentException.class,
                () -> new PackageChoiceStore.Choice(first, true, null), "null hosts");
        for (String host : new String[]{"", "a b", "a/b", "a\\b", "a\tb", "a\u0085b", "a b",
                "x".repeat(1025)}) {
            rejects(IllegalArgumentException.class, () -> choice(first, true, host), "invalid host " + host);
        }
        check(choice(first, true, "דוגמה.example").hosts().size() == 1,
                "an internationalized host is a host");
        Set<String> input = new LinkedHashSet<>(Set.of("b.example.com", "*.example.com", "a.example.com"));
        PackageChoiceStore.Choice sorted = new PackageChoiceStore.Choice(first, true, input);
        input.clear();
        check(sorted.hosts().equals(Set.of("*.example.com", "a.example.com", "b.example.com")),
                "the choice kept the caller's set");
        rejects(UnsupportedOperationException.class, () -> sorted.hosts().add("c.example.com"),
                "mutable host set");

        // Round trip, removal and a restart over the same file.
        PackageChoiceStore store = new PackageChoiceStore(file, MAGIC);
        check(store.snapshot().isEmpty() && !Files.exists(file), "a new store has no choices and no file");
        store.commit(Map.of("fixture.one", choice(first, true, "play.google.com", "market.android.com"),
                "fixture.two", choice(second, false)));
        PackageChoiceStore reopened = new PackageChoiceStore(file, MAGIC);
        check(reopened.snapshot().equals(store.snapshot()) && reopened.snapshot().size() == 2,
                "a restart reads every choice back");
        check(reopened.get("fixture.one").hosts().equals(Set.of("play.google.com", "market.android.com"))
                && reopened.get("fixture.one").allowed() && !reopened.get("fixture.two").allowed(),
                "hosts and switches survive a restart");
        Map<String, PackageChoiceStore.Choice> removal = new HashMap<>();
        removal.put("fixture.two", null);
        store.commit(removal);
        check(store.get("fixture.two") == null && new PackageChoiceStore(file, MAGIC).get("fixture.two") == null,
                "a removal is published and durable");
        check(new PackageChoiceStore(file, MAGIC + 1).snapshot().isEmpty(),
                "another kind of choice file is not read as this one");
        store.commit(Map.of());
        check(store.get("fixture.one") != null, "an empty commit changes nothing");
        rejects(UnsupportedOperationException.class, () -> store.snapshot().clear(), "mutable snapshot");
        for (String name : new String[]{"", "1fixture", "fixture/one", "../fixture", "fixture one", "x".repeat(256)}) {
            rejects(IllegalArgumentException.class, () -> store.commit(Map.of(name, choice(first, true))),
                    "invalid package name " + name);
        }
        check(store.snapshot().size() == 1, "rejected names published nothing");

        // A write that cannot replace the file changes neither the file nor memory.
        noTemporaryFiles(root, "successful writes");
        byte[] before = Files.readAllBytes(file);
        Path blocked = root.resolve("blocked");
        Files.createDirectories(blocked.resolve("occupied"));
        PackageChoiceStore failing = new PackageChoiceStore(blocked, MAGIC);
        rejects(IllegalStateException.class, () -> failing.commit(Map.of("fixture.one", choice(first, true))),
                "a replacement over a directory");
        check(failing.snapshot().isEmpty(), "a failed write was published");
        check(Files.isDirectory(blocked.resolve("occupied")), "a failed write damaged the target");
        noTemporaryFiles(root, "failed write");
        check(Arrays.equals(before, Files.readAllBytes(file)), "the failure touched another store's file");

        // Damaged files grant nothing.
        damaged(file, new byte[0], "empty file");
        damaged(file, new byte[]{1, 2, 3}, "truncated header");
        damaged(file, encode(MAGIC + 7, 0, () -> { }), "unknown version");
        damaged(file, encode(MAGIC, -1, () -> { }), "negative count");
        damaged(file, encode(MAGIC, 1, () -> {
            CURRENT.writeUTF("fixture.one"); CURRENT.writeUTF(first);
        }), "truncated row");
        damaged(file, encode(MAGIC, 1, () -> {
            CURRENT.writeUTF("fixture.one"); CURRENT.writeUTF(first); CURRENT.writeBoolean(true);
            CURRENT.writeInt(0); CURRENT.writeByte(0);
        }), "trailing data");
        damaged(file, encode(MAGIC, 2, () -> {
            for (int i = 0; i < 2; i++) {
                CURRENT.writeUTF("fixture.one"); CURRENT.writeUTF(first); CURRENT.writeBoolean(true);
                CURRENT.writeInt(0);
            }
        }), "duplicate package");
        damaged(file, encode(MAGIC, 1, () -> {
            CURRENT.writeUTF("fixture.one"); CURRENT.writeUTF(first); CURRENT.writeBoolean(true);
            CURRENT.writeInt(2); CURRENT.writeUTF("a.example.com"); CURRENT.writeUTF("a.example.com");
        }), "duplicate host");
        damaged(file, encode(MAGIC, 1, () -> {
            CURRENT.writeUTF("fixture.one"); CURRENT.writeUTF("owner"); CURRENT.writeBoolean(true);
            CURRENT.writeInt(0);
        }), "invalid owner");
        damaged(file, encode(MAGIC, 1, () -> {
            CURRENT.writeUTF("../fixture"); CURRENT.writeUTF(first); CURRENT.writeBoolean(true);
            CURRENT.writeInt(0);
        }), "invalid package name");
        damaged(file, encode(MAGIC, 1, () -> {
            CURRENT.writeUTF("fixture.one"); CURRENT.writeUTF(first); CURRENT.writeBoolean(true);
            CURRENT.writeInt(1); CURRENT.writeUTF("a b");
        }), "invalid host");
        Path directory = root.resolve("a-directory");
        Files.createDirectories(directory);
        check(new PackageChoiceStore(directory, MAGIC).snapshot().isEmpty(), "a directory is not a choice file");

        // In memory only: nothing is written anywhere.
        PackageChoiceStore memory = new PackageChoiceStore();
        memory.commit(Map.of("fixture.memory", choice(first, true, "example.com")));
        check(memory.get("fixture.memory").allowed(), "an in-memory store keeps its choices");
        noTemporaryFiles(root, "in-memory store");

        System.out.println("PackageChoiceStoreTest all passed: " + checks + " checks");
    }
}
