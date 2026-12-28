package dev.codediffinbox.git

import dev.codediffinbox.msg

private data class Upstream(val remote: String, val branch: String, val tracking: String)

internal data class BaseChange(
    val localRef: String,
    val localId: String,
    val remoteBranch: String,
    val remoteId: String,
    val trackingRef: String,
    val behind: Boolean,
)

private suspend fun Git.upstreamFor(ref: String): Upstream? {
    val names = remotes()
    if (ref.startsWith("refs/remotes/")) {
        val name = ref.removePrefix("refs/remotes/")
        val remote = names.filter { name.startsWith("$it/") }.maxByOrNull { it.length } ?: return null
        return Upstream(remote, "refs/heads/" + name.removePrefix("$remote/"), ref)
    }
    if (!ref.startsWith("refs/heads/") || names.isEmpty()) return null
    val (remote, branch, tracking) = upstream(ref).takeIf { it.size == 3 } ?: return null
    if (remote.isNotEmpty()) {
        if (remote !in names || !branch.startsWith("refs/heads/") || !tracking.startsWith("refs/remotes/")) return null
        return Upstream(remote, branch, tracking)
    }
    if ("origin" !in names) return null
    return Upstream("origin", ref, "refs/remotes/origin/" + ref.removePrefix("refs/heads/"))
}

/** Compare branch tips, not the merge base used as the left side of the diff. */
internal suspend fun Repository.baseChange(configured: String): BaseChange? {
    checkIdentity()
    val (ref, id) = baseTip(baseName(configured)) ?: return null
    val upstream = git.upstreamFor(ref) ?: return null
    val remote = git.remoteTip(upstream.remote, upstream.branch) ?: throw ReviewError(msg("base.offline"))
    if (remote == id) return null
    // An advertised object may not have been fetched yet. Different IDs alone do not prove ancestry.
    val known = git.objects(listOf(remote), checkOnly = true).utf8().startsWith("$remote commit ")
    val ancestor = if (known) git.ancestor(id, remote).utf8().trim() else null
    if (ancestor == remote) return null
    return BaseChange(ref, id, upstream.remote + "/" + upstream.branch.removePrefix("refs/heads/"),
        remote, upstream.tracking, ancestor == id)
}

/** Update Project can fetch the tracking ref without moving an inactive local branch. */
internal suspend fun Repository.updatedBase(configured: String, change: BaseChange): String? {
    checkIdentity()
    val (ref, id) = baseTip(baseName(configured)) ?: return null
    if (id == change.remoteId) return ref
    if (change.trackingRef != ref && resolve(change.trackingRef) == change.remoteId) return change.trackingRef
    return null
}
