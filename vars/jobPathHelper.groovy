#!/usr/bin/env groovy
/**
 * jobPathHelper.groovy
 *
 * Resolves a job path within a Jenkins folder structure.
 * Supports both nested folders ("ALPHA/Utils/build") and flat ("build_legacy").
 */

def resolve(String prefix, String canonicalSuffix, String legacySuffix = null) {
    def normalized = (prefix ?: '').trim().replaceAll('/+$', '')
    if (!normalized) {
        return canonicalSuffix
    }
    // Instance-root prefixes use the legacy (flat cloud/...) layout they are actually
    // seeded with: the product folder ('ALPHA','BETA') and its staging mirror
    // ('ALPHA/staging','BETA/staging'). Genuinely nested paths (e.g. 'ALPHA/Utils') use the
    // new/canonical layout. (A later step flips a staging root to canonical once its Environment/
    // jobs are actually seeded there.)
    if (legacySuffix && isLegacyLayoutPrefix(normalized)) {
        return "${normalized}/${legacySuffix}"
    }
    return "${normalized}/${canonicalSuffix}"
}

private boolean isLegacyLayoutPrefix(String normalized) {
    def parts = normalized.split('/')
    return parts.length == 1 || (parts.length == 2 && parts[1].toLowerCase() == 'staging')
}
