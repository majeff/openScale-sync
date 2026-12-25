# ![openScale sync logo](https://github.com/oliexdev/openScale/blob/master/docs/sync/openscale_sync.png) openScale sync

[繁體中文（主要維護版本）](README.md) | English

This project is a fork of [oliexdev/openScale-sync](https://github.com/oliexdev/openScale-sync).
The fork's planned distribution is Android debug APKs only; it is not published to Google Play
or the Apple App Store. Upstream releases and store listings are separate from this fork.
The debug application ID is `com.health.openscale.sync.debug`; it installs separately and does
not automatically share settings with upstream releases. Only authorize USB debugging on trusted
computers, and disable it after testing.

> [!IMPORTANT]
> Weight is synced in kilograms (kg). Body fat, muscle mass, and body water are all synced in percent (%). Conversions to other units must be handled by the receiving program.

> [!NOTE]
> The generic inbound transport can carry readings without weight with openScale provider API v5
> or newer. Health Connect supports two-way synchronization for blood pressure and blood glucose,
> including glucose value and meal context. Uric acid has no standard Health Connect record type
> and remains local to openScale. In generic backend payloads, the four new built-in clinical keys
> retain the `builtin.` prefix to distinguish them from legacy custom fields with the same name.

# Summary :clipboard:
* ***Seamless External Service Integration:*** Synchronize with Health Connect, Wger, Endurain, SparkyFitness, InfluxDB, generic Webhooks, MQTT (versions 3.1 and 5.0, including Home Assistant discovery), and a folder selected through Android's system picker.
* ***Ordered Real-time Synchronization:*** Automatically synchronize inserts, edits, deletes and clears. Services can be reordered on the overview; services higher in the list synchronize first.
* ***Health Connect Deduplication:*** Foreign records with exactly the same timestamp are collapsed into one inbound openScale measurement.
* ***Stable Folder Archives:*** Format v2 groups each user's yearly data into at most body/vitals/activity/sleep gzip files. Archives are not overwritten when their compressed content is unchanged.
* ***Two-way Synchronization:*** Measurements that other apps wrote to Health Connect, Wger or MQTT can be imported back into openScale, filling the gaps your scale did not record. Each service has its own direction setting: export only, import only, or both.
* ***Optional Background Synchronization:*** Let the app reconcile everything every few hours, as a safety net for when the instant sync could not run.
* ***On-Demand Full Synchronization:*** Initiate a complete data synchronization manually whenever needed.
* ***Automatic Retry:*** A sync that could not be delivered is retried on its own with the current data, and any measurement still waiting is shown to you.
* ***Multi-User Aware:*** MQTT, InfluxDB and Webhook keep every openScale user separate; Health Connect, Wger, Endurain and SparkyFitness sync the user you select.

## Device validation notes

The maintainer's primary device-validation environment currently includes Google Health Connect, folder backup, BDR208, and QN-Scale. The QN analysis baseline is YunKangBao device firmware `V49.0`. Its protocol can return timestamped stored-history 0xB4 records, but openScale currently only acknowledges them to avoid importing another user's records; QN history is not yet imported into openScale. Refer to each Release and device log for the tested scope and versions.

## MQTT compatibility format

- A single-measurement payload keeps its existing fields and may add `endDate` (the same MQTT date format as `date`) and `recordKind` (`INSTANT`, `INTERVAL`, or `SESSION`). Existing numeric fields are unchanged.
- The retained history payload keeps the existing `fields`, `units`, and `rows` structure and column order. Optional `timing` entries align with `rows` and contain `end_date_ms` and `record_kind`, so existing consumers can ignore them safely.
- Generic `values` use stable builtin identities for steps, distance, active/total calories, exercise, sleep, and vitals without changing the established canonical columns.
* ***Configurable Service Activation:*** Easily enable or disable individual external services to tailor your synchronization preferences.
* ***Intelligent Foreground Service:*** Utilizes a foreground service that activates only when required, minimizing battery consumption.
* ***Intuitive User Interface:*** Enjoy a user-friendly graphical interface for effortless navigation and control.

# Privacy :lock:
This app has no ads and requests no unnecessary permissions, see [privacy policy](https://github.com/oliexdev/openScale-sync/wiki/Privacy-Policy) for more details. Health Connect is device-local data exchange, not cloud backup. Folder backup uses Android's system picker and can access only the selected local or cloud-provider folder. It needs no Google OAuth, uses gzip compression, and splits data by user, category and year.

# Questions & Issues :thinking:

For general usage, see the upstream [openScale sync wiki](https://github.com/oliexdev/openScale-sync/wiki). Report fork-specific issues to this fork's maintainers, not to the upstream project.

# Donations :heart:

If you would like to support this project's further development, the creator of this project or the continuous maintenance of this project, feel free to donate via [![PayPal Donation](https://img.shields.io/badge/PayPal-00457C?style=for-the-badge&logo=paypal&logoColor=white)](https://www.paypal.com/cgi-bin/webscr?cmd=_s-xclick&hosted_button_id=H5KSTQA6TKTE4&source=url) or become a [![GitHub Sponsor](https://img.shields.io/badge/sponsor-30363D?style=for-the-badge&logo=GitHub-Sponsors&logoColor=#white)](https://github.com/sponsors/oliexdev). Your donation is highly appreciated. Thank you!

# Contributing :+1:

If you found a bug, have an idea how to improve the openScale sync app or have a question, please create new issue or comment existing one. If you would like to contribute code, fork the repository and send a pull request.

# Screenshots :eyes:

<table>
  <tr>
    <th>
        <a href="fastlane/metadata/android/en-US/images/phoneScreenshots/1_en-GB.png" target="_blank">
        <img src='fastlane/metadata/android/en-US/images/phoneScreenshots/1_en-GB.png' width='200px' alt='image missing' /> </a>
    </th>
    <th>
        <a href="fastlane/metadata/android/en-US/images/phoneScreenshots/2_en-GB.png" target="_blank">
        <img src='fastlane/metadata/android/en-US/images/phoneScreenshots/2_en-GB.png' width='200px' alt='image missing' /> </a>
    </th>
    <th>
        <a href="fastlane/metadata/android/en-US/images/phoneScreenshots/3_en-GB.png" target="_blank">
        <img src='fastlane/metadata/android/en-US/images/phoneScreenshots/3_en-GB.png' width='200px' alt='image missing' /> </a>
    </th>
    <th>
        <a href="fastlane/metadata/android/en-US/images/phoneScreenshots/4_en-GB.png" target="_blank">
        <img src='fastlane/metadata/android/en-US/images/phoneScreenshots/4_en-GB.png' width='200px' alt='image missing' /> </a>
    </th>
  </tr>
</table>

# License :page_facing_up:

openScale sync is licensed under the GPL v3, see LICENSE file for full notice.

    Copyright (C) 2025  olie.xdev <olie.xdev@googlemail.com>

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <http://www.gnu.org/licenses/>
