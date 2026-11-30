---
translation_of: "odin-akkaunt-dlya-doma-i-sayta"
slug: "one-account-for-your-home-server-and-growerhub"
title: "One GrowerHub account at home and on the website"
summary: "Sign in to your home farm with Google, Yandex or your GrowerHub password, and see when your sensors last reported."
created_at: "2026-11-30"
updated_at: "2026-11-30"
cluster: "mini-ferma-i-neskolko-boksov"
product_cta: false
tags: ["home server", "sign-in", "sensors"]
related: ["lokalnyy-growerhub-bez-interneta"]
hero_image: "/screenshots/en/home-account-login.webp"
hero_alt: "The home GrowerHub dashboard offers website sign-in and password sign-in"
---

Your home dashboard and the GrowerHub website now use the same farm owner account. A paired home server in reliability mode receives the owner's profile on its next exchange after the update. Greenhouses, devices, assignments and routines stay with the farm.

## Sign in from your phone or computer

1. Connect to your home network and open the usual HTTPS address for your home GrowerHub.
2. Choose **Sign in with GrowerHub**. On the website, use the Google or Yandex account linked to your profile, or your GrowerHub email and password. If you're already signed in, you'll go straight to confirmation.
3. Check the farm name and home address. Choose **Sign in to the home server**. The same tab takes you back to the home dashboard.

You can also enter your GrowerHub email and password directly on the home sign-in page. An installation that has yet to be paired uses the owner's initial credentials. After pairing, the previous home password is a recovery option for the same account under its website email.

## When the internet goes down

Password sign-in works over your home network. If you usually use Google or Yandex and want an offline password, set one in your website profile while the home server is in reliability mode. Give it time to sync. Do the same after changing your password. In autonomous mode the server uses the last account data it received and shows only local sign-in. During a temporary outage you can use the password form immediately.

## Find your sensor readings

Open your farm on the website in reliability mode. Grovika and devices on your paired Zigbee coordinator send readings through the home server. Each timestamp shows when the home server received the measurement. A quiet device keeps the timestamp of its last report.

During an internet outage the website shows the last values it received. The home dashboard keeps recording measurements and history. When the connection returns, the website receives each device's latest readings. Intermediate samples covering the whole outage remain in home history. In autonomous mode readings stay at home until you switch back to reliability mode.
