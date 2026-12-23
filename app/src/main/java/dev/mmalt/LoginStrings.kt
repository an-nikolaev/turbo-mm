package dev.mmalt

internal fun UiStrings.loginText(ru: String, en: String) = if (this == UiStrings.English) en else ru

internal fun UiStrings.addressHint(issue: AddressIssue) = when (issue) {
    AddressIssue.Insecure -> loginText("Используйте защищённый адрес https://", "Use a secure https:// address")
    AddressIssue.ExtraPath -> loginText(
        "Укажите базовый адрес Mattermost без параметров и фрагмента, например example.org/chat",
        "Enter the Mattermost base URL without a query or fragment, e.g. example.org/chat",
    )
    AddressIssue.Invalid -> invalidAddress
}

internal fun UiStrings.loginIdLabel(methods: LoginMethods) = when {
    methods.email && (methods.username || methods.ldap) -> loginText("Почта или логин", "Email or username")
    methods.email -> loginText("Электронная почта", "Email address")
    methods.ldap && !methods.username -> loginText("Логин LDAP", "LDAP username")
    else -> loginText("Логин", "Username")
}

// Never echo a server's response body or a submitted credential in a status message.
internal fun UiStrings.loginError(issue: LoginIssue) = when (issue) {
    LoginIssue.Network -> loginText(
        "Нет связи с сервером. Проверьте адрес, интернет и подключение к VPN.",
        "Could not reach the server. Check the address, internet connection and VPN.",
    )
    LoginIssue.Tls -> loginText(
        "Не удалось установить защищённое соединение. Проверьте адрес и сертификат сервера.",
        "Could not establish a secure connection. Check the address and server certificate.",
    )
    LoginIssue.InvalidServer -> loginText(
        "Неожиданный ответ Mattermost. Проверьте адрес сервера.",
        "Unexpected response from Mattermost. Check the server address.",
    )
    LoginIssue.Redirect -> loginText(
        "Сервер перенаправил запрос. Укажите конечный HTTPS-адрес Mattermost.",
        "The server redirected the request. Enter the final HTTPS address of your Mattermost server.",
    )
    LoginIssue.Unavailable -> loginText(
        "Сервер не смог обработать запрос. Попробуйте позже.",
        "The server could not handle the request. Try again later.",
    )
    LoginIssue.RateLimited -> loginText("Слишком много попыток. Попробуйте позже.", "Too many attempts. Try again later.")
    LoginIssue.Credentials -> loginText("Проверьте логин и пароль.", "Check your username and password.")
    LoginIssue.EmailUnverified -> loginText(
        "Подтвердите почту по ссылке из письма Mattermost, затем войдите снова.",
        "Verify your email using the link from Mattermost, then sign in again.",
    )
    LoginIssue.Inactive -> loginText(
        "Аккаунт отключён. Обратитесь к администратору Mattermost.",
        "This account is inactive. Contact your Mattermost administrator.",
    )
    LoginIssue.MfaRequired -> loginText(
        "Введите шестизначный код из приложения-аутентификатора.",
        "Enter the six-digit code from your authenticator app.",
    )
    LoginIssue.InvalidCode -> loginText("Проверьте одноразовый код.", "Check your one-time code.")
}
