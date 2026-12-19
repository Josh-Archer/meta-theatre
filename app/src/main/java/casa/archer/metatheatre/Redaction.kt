package casa.archer.metatheatre

private val SECRET_PARAMETER = Regex("(?i)\\b(X-Plex-Token|api_key|ApiKey)=[^&\\s\"']+")

/**
 * Masks the access tokens Plex and Jellyfin carry in URLs (`X-Plex-Token=`, `api_key=`,
 * `ApiKey=`). Use it on any text that can hold a media URL before it reaches a log line
 * or the panel's error text.
 */
internal fun redactSecrets(text: String): String = SECRET_PARAMETER.replace(text) { "${it.groupValues[1]}=***" }
