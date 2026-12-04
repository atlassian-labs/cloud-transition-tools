package com.atlassian.ctt.config

// The jcma loader needs the caller's Jira DC credentials. Leaving them out is the caller's error (400), unlike a
// missing or wrong setting in application.properties, which is the server's (500).
class MissingDcCredentialsException(
    message: String,
) : RuntimeException(message)
