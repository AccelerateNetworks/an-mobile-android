/*
 * Copyright (c) 2010-2026 Belledonne Communications SARL.
 *
 * This file is part of linphone-android
 * (see https://www.linphone.org).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linphone.contacts

import java.util.Locale
import org.linphone.utils.WireNumberCanonicalizer

/**
 * Pure contact & provisioned VCard4 friend-list deduplication helpers for an-mobile-android#39.
 *
 * Fixes duplicate contacts caused by provisioning (stale VCard4 friend lists left behind when
 * `[misc] contacts-vcard-list` rotates URL/token, duplicate VCard4 lists, or overlapping
 * directory + native contacts) without ever touching user-configured CardDAV lists or silently
 * dropping any phone number or SIP address.
 */
object ContactDeduplicator {
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val NANP_11_REGEX = Regex("^1[2-9]\\d{2}[2-9]\\d{6}$")

    data class FriendListDescriptor(
        val index: Int,
        val displayName: String,
        val uri: String,
        val isVCard4Directory: Boolean,
        val isProtectedBuiltIn: Boolean,
        val friendCount: Int
    )

    data class ContactCandidate(
        val index: Int,
        val nativePointer: Long,
        val displayName: String,
        val phoneNumbers: List<String>,
        val sipUris: List<String>,
        val isNative: Boolean,
        val isReadOnly: Boolean,
        val isStarred: Boolean
    )

    /**
     * Returns indices of stale or duplicate provisioned VCard4 friend lists to remove.
     *
     * Rules:
     *  - Never marks built-in lists (Native / Linphone / ApplicationCache) or user-added CardDAV
     *    lists for removal — ONLY `isVCard4Directory` lists are eligible.
     *  - When [activeProvisionedUri] (from `[misc] contacts-vcard-list`) is non-blank and at least
     *    one VCard4 list matches it (exact match on `uri` or `displayName`, since liblinphone sets
     *    `displayName = uri` for provisioned VCard4 lists), any other VCard4 list with a different
     *    URI is considered stale (left behind by a previous provisioning URL/token) and marked for
     *    removal.
     *  - If multiple VCard4 lists share the active URI (or the same exact URI when no config URI
     *    is set), keeps [preferredKeepIndex] if it is in that group; otherwise keeps the list with
     *    the highest `friendCount` (tie-break: **earliest** `index`, consistent across Android & iOS).
     */
    fun selectStaleOrDuplicateVCard4ListsToRemove(
        lists: List<FriendListDescriptor>,
        activeProvisionedUri: String = "",
        preferredKeepIndex: Int? = null
    ): List<Int> {
        val vcardLists = lists.filter { !it.isProtectedBuiltIn && it.isVCard4Directory }
        if (vcardLists.size <= 1) return emptyList()

        val activeTrimmed = activeProvisionedUri.trim()
        val toRemove = LinkedHashSet<Int>()

        if (activeTrimmed.isNotEmpty()) {
            val matchingActive = vcardLists.filter {
                it.uri.trim() == activeTrimmed || it.displayName.trim() == activeTrimmed
            }
            if (matchingActive.isNotEmpty()) {
                val activeIndices = matchingActive.map { it.index }.toHashSet()
                for (item in vcardLists) {
                    if (!activeIndices.contains(item.index)) {
                        toRemove.add(item.index)
                    }
                }
                if (matchingActive.size > 1) {
                    val winner = pickFriendListWinner(matchingActive, preferredKeepIndex)
                    for (item in matchingActive) {
                        if (item.index != winner.index) {
                            toRemove.add(item.index)
                        }
                    }
                }
                return toRemove.sorted()
            }
        }

        // Fallback when no active config URI matches: collapse exact-URI VCard4 duplicates
        val grouped = LinkedHashMap<String, MutableList<FriendListDescriptor>>()
        for (item in vcardLists) {
            val key = item.uri.trim().ifEmpty { item.displayName.trim() }
            if (key.isEmpty()) continue
            grouped.getOrPut(key) { mutableListOf() }.add(item)
        }
        for ((_, group) in grouped) {
            if (group.size <= 1) continue
            val winner = pickFriendListWinner(group, preferredKeepIndex)
            for (item in group) {
                if (item.index != winner.index) {
                    toRemove.add(item.index)
                }
            }
        }
        return toRemove.sorted()
    }

    private fun pickFriendListWinner(
        group: List<FriendListDescriptor>,
        preferredKeepIndex: Int?
    ): FriendListDescriptor {
        if (preferredKeepIndex != null) {
            val preferred = group.firstOrNull { it.index == preferredKeepIndex }
            if (preferred != null) return preferred
        }
        var best = group[0]
        for (i in 1 until group.size) {
            val cand = group[i]
            if (cand.friendCount > best.friendCount ||
                (cand.friendCount == best.friendCount && cand.index < best.index)
            ) {
                best = cand
            }
        }
        return best
    }

    fun normalizeName(raw: String): String {
        return raw.trim().replace(WHITESPACE_REGEX, " ").lowercase(Locale.ROOT)
    }

    /**
     * Normalizes all phone numbers and SIP URIs on a contact into a canonical set of endpoint keys.
     */
    fun normalizeEndpoints(phoneNumbers: List<String>, sipUris: List<String>): Set<String> {
        val out = LinkedHashSet<String>()
        for (raw in phoneNumbers) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val canonical = WireNumberCanonicalizer.canonicalWire(trimmed)
            val key = if (NANP_11_REGEX.matches(canonical)) {
                canonical
            } else {
                val stripped = trimmed.filter { it.isDigit() || it == '+' }
                if (stripped.isNotEmpty()) stripped else trimmed.lowercase(Locale.ROOT)
            }
            out.add("tel:$key")
        }
        for (raw in sipUris) {
            var s = raw.trim()
            if (s.isEmpty()) continue
            val lower = s.lowercase(Locale.ROOT)
            s = when {
                lower.startsWith("sips:") -> s.substring(5)
                lower.startsWith("sip:") -> s.substring(4)
                else -> s
            }
            val semi = s.indexOf(';')
            if (semi >= 0) s = s.substring(0, semi)
            val q = s.indexOf('?')
            if (q >= 0) s = s.substring(0, q)
            s = s.trim()
            if (s.isEmpty()) continue

            val at = s.indexOf('@')
            if (at > 0) {
                val userRaw = s.substring(0, at).trim()
                val domain = s.substring(at + 1).trim().lowercase(Locale.ROOT)
                val userCanon = WireNumberCanonicalizer.canonicalWire(userRaw)
                if (NANP_11_REGEX.matches(userCanon)) {
                    out.add("tel:$userCanon")
                } else {
                    out.add("sip:${userRaw.lowercase(Locale.ROOT)}@$domain")
                }
            } else {
                val canon = WireNumberCanonicalizer.canonicalWire(s)
                if (NANP_11_REGEX.matches(canon)) {
                    out.add("tel:$canon")
                } else {
                    out.add("sip:${s.lowercase(Locale.ROOT)}")
                }
            }
        }
        return out
    }

    /**
     * O(n) name-bucketed contact deduplication preserving input order and guaranteeing zero lost
     * phone numbers or SIP addresses:
     *  - Same non-zero [ContactCandidate.nativePointer] always collapses (handles MagicSearch
     *    returning the same underlying Friend twice).
     *  - Two distinct native address-book contacts are NEVER merged with each other (matching the
     *    OS Contacts app); at least one side must be a non-native/directory entry.
     *  - Same non-blank normalized displayName where one contact's normalized endpoint set is a
     *    subset of (or equal to) the other's collapses, keeping the richer/superset contact and
     *    eliminating order-dependence (`A{x}, B{y}, C{x,y}` -> keeps only `C`).
     *  - On equal endpoint count, prefers starred, then presence/SIP-bearing directory entry (so
     *    SIP lookup & BLF presence are preserved), then non-read-only, then earliest.
     *  - Distinct people sharing a company main number (different names) NEVER collapse.
     *  - Same-named contacts with disjoint endpoints do NOT silently drop either contact.
     */
    fun deduplicateIndices(candidates: List<ContactCandidate>): List<Int> {
        if (candidates.size <= 1) {
            return candidates.map { it.index }
        }

        class Entry(
            val candidate: ContactCandidate,
            val normName: String,
            val endpoints: Set<String>,
            val hasSipUri: Boolean,
            var alive: Boolean = true
        )

        val entries = ArrayList<Entry>(candidates.size)
        val seenPointers = HashSet<Long>(candidates.size)
        val byName = HashMap<String, MutableList<Entry>>()

        for (cand in candidates) {
            if (cand.nativePointer != 0L && !seenPointers.add(cand.nativePointer)) {
                continue
            }
            val normName = normalizeName(cand.displayName)
            val endpoints = normalizeEndpoints(cand.phoneNumbers, cand.sipUris)
            val entry = Entry(
                candidate = cand,
                normName = normName,
                endpoints = endpoints,
                hasSipUri = cand.sipUris.any { it.isNotBlank() }
            )

            if (normName.isEmpty()) {
                entries.add(entry)
                continue
            }

            val bucket = byName.getOrPut(normName) { mutableListOf() }
            var subsumedByExisting = false
            val toKill = mutableListOf<Entry>()

            for (existing in bucket) {
                if (!existing.alive) continue
                if (!canCollapseByEndpoints(existing.candidate, existing.endpoints, cand, endpoints)) {
                    continue
                }
                if (isBetterWinner(
                        entry.endpoints, entry.candidate, entry.hasSipUri,
                        existing.endpoints, existing.candidate, existing.hasSipUri
                    )
                ) {
                    toKill.add(existing)
                } else {
                    subsumedByExisting = true
                    break
                }
            }

            if (!subsumedByExisting) {
                for (dead in toKill) {
                    dead.alive = false
                }
                bucket.removeAll { !it.alive }
                bucket.add(entry)
                entries.add(entry)
            }
        }

        val out = ArrayList<Int>(entries.size)
        for (e in entries) {
            if (e.alive) out.add(e.candidate.index)
        }
        return out
    }

    private fun canCollapseByEndpoints(
        a: ContactCandidate,
        aEndpoints: Set<String>,
        b: ContactCandidate,
        bEndpoints: Set<String>
    ): Boolean {
        // Never collapse two distinct native address-book contacts with each other
        if (a.isNative && b.isNative) {
            return false
        }
        if (aEndpoints.isEmpty() && bEndpoints.isEmpty()) {
            return true
        }
        if (aEndpoints.isEmpty() || bEndpoints.isEmpty()) {
            return false
        }
        return aEndpoints.containsAll(bEndpoints) || bEndpoints.containsAll(aEndpoints)
    }

    private fun isBetterWinner(
        challengerEndpoints: Set<String>,
        challenger: ContactCandidate,
        challengerHasSip: Boolean,
        incumbentEndpoints: Set<String>,
        incumbent: ContactCandidate,
        incumbentHasSip: Boolean
    ): Boolean {
        if (challengerEndpoints.size != incumbentEndpoints.size) {
            return challengerEndpoints.size > incumbentEndpoints.size
        }
        if (challenger.isStarred != incumbent.isStarred) {
            return challenger.isStarred
        }
        if (challengerHasSip != incumbentHasSip) {
            return challengerHasSip
        }
        if (challenger.isReadOnly != incumbent.isReadOnly) {
            return !challenger.isReadOnly
        }
        return false
    }
}
