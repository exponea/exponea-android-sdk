---
title: Configuration for Android SDK
slug: android-sdk-configuration
category:
  uri: /branches/2/categories/guides/Developers
parent:
  uri: android-sdk-setup
content:
  excerpt: Full configuration reference for the Android SDK
---

This page provides an overview of all configuration parameters for the SDK. You can either configure the SDK in code using an `ExponeaConfiguration` object or in a file called `exponea_configuration.json` inside the `assets` folder of your application. 

> 📘
>
> Refer to [Initialize the SDK](https://documentation.bloomreach.com/engagement/docs/android-sdk-setup#initialize-the-sdk) for instructions.

## Configuration parameters

* `integrationConfig`
    * Use this property to set your integration configuration.
    * Use `ProjectConfig` to set up integration with a project using `projectToken`, `authorization` and `baseUrl`, or `StreamConfig` to set up [event stream](https://documentation.bloomreach.com/data-hub/docs/event-streams) integration using `streamId` and `baseUrl`.
    * Example:
   ```kotlin
   integrationConfig = ProjectConfig(
       baseUrl = "https://api.exponea.com",
       projectToken = "YOUR_PROJECT_TOKEN",
       authorization = "Token YOUR_API_KEY"
   )
   ```
  or
   ```kotlin
   integrationConfig = StreamConfig(
       baseUrl = "https://api.exponea.com",
       streamId = "YOUR_STREAM_ID"
   )
   ```

* `projectToken`
   * **Deprecated** - Please use `integrationConfig` property instead.
   * Your project token. You can find this in the {user.mkg} web app under `Project settings` > `Access management` > `API`.

* `authorization`
   * **Deprecated** - Please use `integrationConfig` property instead.
   * Format `"Token <token>"` where `<token>` is an {user.mkg} API key.
   * The token must be an {user.mkg} **public** key. See [Mobile SDKs API Access Management](https://documentation.bloomreach.com/engagement/docs/mobile-sdks-api-access-management) for details.
   * For more information, refer to [Exponea API documentation](https://docs.exponea.com/reference#access-keys).

* `baseURL`
  * **Deprecated** - Please use `integrationConfig` property instead.
  * Your API base URL which can be found in the {user.mkg} web app under `Project settings` > `Access management` > `API`.
  * Default value `https://api.exponea.com`.
  * If you have custom base URL, you must set this property.

* `projectRouteMap`
  * **Deprecated** - please use `integrationRouteMap` property instead. 
  * If you need to track events into more than one project, you can define project information for "event types" which should be tracked multiple times.
    Example:
    ```kotlin
    var projectRouteMap = mapOf<EventType, List<ExponeaProject>> (
        EventType.TRACK_CUSTOMER to listOf(
            ExponeaProject(
                "https://api.exponea.com",
                "YOUR_PROJECT_TOKEN",
                "Token YOUR_API_KEY"
            )
        )
    )
    ```

* `integrationRouteMap`
  * If you need to track events into more than one project, you can define integration configuration for "event types" which should be tracked multiple times.
  * **Only applicable when `integrationConfig` is `ProjectConfig`.** Ignored for `StreamConfig`.
  * Example:
    ```kotlin
    var integrationRouteMap = mapOf<EventType, List<ProjectConfig>> (
        EventType.TRACK_CUSTOMER to listOf(
            ProjectConfig(
                "https://api.exponea.com",
                "YOUR_PROJECT_TOKEN",
                "Token YOUR_API_KEY"
            )
        )
    )
    ```

* `defaultProperties`
  * A list of properties to be added to all tracking events.
  * Default value: `nil`

* `allowDefaultCustomerProperties`
  * Flag to apply `defaultProperties` list to `identifyCustomer` tracking event
  * Default value: `true`

* `automaticSessionTracking`
  * Flag to control the automatic tracking of `session_start` and `session_end` events.
  * Default value: `true`

* `sessionTimeout`
  * The session is the actual time spent in the app. It starts when the app is launched and ends when the app goes into the background.
  * This value is used to calculate the session timing.
  * Default value: `60` seconds.
  * Read more about [Tracking Sessions](https://documentation.bloomreach.com/engagement/docs/android-sdk-tracking#session)

* `automaticPushNotification`
  * Controls if the SDK will handle push notifications automatically.
  * Default value: `true`

* `pushIcon`
  * Icon to be displayed in a push notification.
  * Refer to https://developer.android.com/design/ui/mobile/guides/home-screen/notifications#notification-header for details.

* `pushAccentColor`
  * Accent color of push notification. Changes the color of the small icon and the notification buttons. For example: `Color.GREEN`.
  * This is a color ID, not a resource ID. When using colors from resources you must specify the resource, for example: `context.resources.getColor(R.color.something)`.
  * Refer to https://developer.android.com/design/ui/mobile/guides/home-screen/notifications#notification-header for details.

* `pushChannelName`
  * Name of the channel to be created for the push notifications.
  * Only available for API level 26+. Refer to https://developer.android.com/training/notify-user/channels for details.

* `pushChannelDescription`
  * Description of the channel to be created for the push notifications.
  * Only available for API level 26+. Refer to https://developer.android.com/training/notify-user/channels for details.

* `pushChannelId`
  * Channel ID for push notifications.
  * Only available for API level 26+. Refer to https://developer.android.com/training/notify-user/channels for details.

* `pushNotificationImportance`
  * Notification importance for the notification channel.
  * Only available for API level 26+. Refer to https://developer.android.com/training/notify-user/channels for details.

* `tokenTrackFrequency`
  * Indicates the frequency with which the SDK should track the push notification token to {user.mkg}.
  * Default value: `ON_TOKEN_CHANGE`
  * Possible values:
    * `ON_TOKEN_CHANGE` - tracks the push token if it differs from a previously tracked one. The SDK also automatically refreshes the `notification_state` event every 30 days, even when the token hasn't changed.
    * `EVERY_LAUNCH` - tracks the push token once per app launch (process start). Returning to the foreground doesn't track it again, unless the push permission changed.
    * `DAILY` - tracks the push token at most once per local calendar day.
  * Whatever the frequency, the SDK tracks a fresh `notification_state` event in these cases:
    * The push permission changes (granted ↔ denied), so the `valid` flag stays in sync. The SDK checks at initialization, when the app returns to the foreground, and after `requestPushAuthorization()`.
    * You call `trackPushToken()` or `trackHmsPushToken()`.
    * You pass an FCM token to `handleNewToken()` or an HMS token to `handleNewHmsToken()`, even if the token string didn't change. If it did change, the SDK first tracks the old token as invalid.
    * You call `anonymize()`. The SDK tracks the token as invalid for the previous customer, then immediately tracks it for the new customer.
    * You call `stopIntegration()`. The SDK tracks the token as invalid and then clears it. After the SDK is initialized again, it doesn't track a token until your app provides one.

* `requirePushAuthorization`
  * **Deprecated** - This property is no longer used and will be removed in a future SDK release.
  * The SDK now always tracks the push token, regardless of this flag. The token is tracked through the `notification_state` event, whose `valid` and `description` properties reflect the user's current notification permission status. Learn more about [Token tracking via notification_state event](https://documentation.bloomreach.com/engagement/docs/android-sdk-push-notifications#token-tracking-via-notification_state-event).

* `maxTries`
  * Controls how many times the SDK should attempt to flush an event before aborting. Useful for example in case the API is down or some other temporary error happens.
  * The SDK will consider the data to be flushed if this number is exceeded and delete the data from the queue.
  * Default value: `10`

* `advancedAuthEnabled`
  * If set, advanced authorization is used for communication with the {user.mkg} APIs listed in [Customer Token Authorization](https://documentation.bloomreach.com/engagement/docs/android-sdk-authorization#customer-token-authorization).
  * **Only applicable when `integrationConfig` is `ProjectConfig`.** Ignored for `StreamConfig`.
  * Refer to the [Authorization for Android SDK](https://documentation.bloomreach.com/engagement/docs/android-sdk-authorization) documentation for details.

* `inAppContentBlocksPlaceholders`
  * If set, all [In-app content blocks for Android SDK](https://documentation.bloomreach.com/engagement/docs/android-sdk-in-app-content-blocks) will be prefetched right after the SDK is initialized.

* `allowWebViewCookies`
  * Flag to enable or disable cookies in WebViews.
  * Default value: `false`
  * > ❗️
    >
    > **Disclaimer**:
    > * For security purposes, cookies are by default disabled in WebViews.
    > * This setting has effect on all WebViews in the application, NOT ONLY the ones used by the SDK.
    > * DO NOT CHANGE THIS SETTING unless you know the risks associated with enabling and storing cookies.
    > * By changing this setting and enabling cookies in WebViews you take full responsibility for any security vulnerabilities or incidents caused by them.

* `manualSessionAutoClose`
  * Determines whether the SDK automatically tracks `session_end` for sessions that remain open when `Exponea.trackSessionStart()` is called multiple times in manual session tracking mode.
  * Default value: `true`

* `applicationId`
  * This `applicationId` defines a unique identifier for the mobile app within the {user.mkg} project. Change this value only if your {user.mkg} project contains and supports multiple mobile apps.
  * This identifier distinguishes between different apps in the same project.
  * Your `applicationId` value must be the same as the one defined in your {user.mkg} project settings.
  * If your {user.mkg} project supports only one app, skip the `applicationId` configuration. The SDK will use the default value automatically.
  * Must be in a specific format, see rules:
    * Starts with one or more lowercase letters or digits
    * Additional words are separated by single hyphens or dots
    * No leading or trailing hyphens or dots
    * No consecutive hyphens or dots
    * Maximum length is 50 characters
    * E.g. `com.example.myapp`, `com-example-myapp`, `my-application1`
  * Default value: `default-application`

* `regenerateDeviceIdOnAnonymize`
  * If `true`, `anonymize()` generates a new `device_id` for the anonymous customer.
  * Default value: `false`

* `inAppMessagesOfflineEnabled`
  * If `true`, the SDK loads all in-app messages including their content in one request instead of the mobile bundle catalog, and preloads their images and fonts. Messages can then be shown without network connection once loaded.
  * Downloads more data than the catalog, where content is requested only for a message about to be shown.
  * The SDK reads the flag when it's initialized. For details, see [Offline in-app messages](https://documentation.bloomreach.com/engagement/docs/android-sdk-in-app-messages#offline-in-app-messages).
  * Versions before 5.6.0 always behave as if this flag were `true`. For details, see the [Android SDK version update guide](https://documentation.bloomreach.com/engagement/docs/android-sdk-version-update#update-to-version-560-or-higher).
  * Default value: `false`
