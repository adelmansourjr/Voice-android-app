package com.example.voice.util

/*
 app side password policy and helpers

 rationale
 - firebase auth requires at least 6 characters on the backend
 - this client side policy is stricter to encourage stronger passwords at signup
 - enforcing on the client improves initial feedback and reduces failed backend calls

 notes
 - client side checks are convenience only they do not replace server side enforcement
 - the requirement text is a runtime string used in ui and kept unchanged to avoid display regressions
*/
object PasswordPolicy {
    // minimum length for the app policy
    const val MIN_LEN: Int = 8

    // lightweight validation performed on the client
    // checks for length uppercase lowercase and digit presence
    // this function intentionally keeps checks simple and fast
    fun isValid(password: String): Boolean {
        if (password.length < MIN_LEN) return false
        val hasUpper = password.any { it.isUpperCase() }
        val hasLower = password.any { it.isLowerCase() }
        val hasDigit = password.any { it.isDigit() }
        return hasUpper && hasLower && hasDigit
    }

    // human readable requirement string used by the ui
    // the content is kept as a runtime string and so is not modified by these comments
    fun requirementText(): String =
        "Password must be at least $MIN_LEN characters and include at least 1 uppercase letter, 1 lowercase letter, and 1 number."
}
