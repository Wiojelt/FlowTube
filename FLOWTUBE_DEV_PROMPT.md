# FlowTube Geliştirme Yönergesi (Dev Prompt)

> **Proje:** FlowTube (Dahili Google / YouTube Girişli Flow Çatalı)  
> **Depo:** [Wiojelt/FlowTube](https://github.com/Wiojelt/FlowTube)  
> **Kaynak (Upstream):** [Flow-Tube/Flow](https://github.com/Flow-Tube/Flow)  
> **Yöntem:** Google OAuth 2.0 Device Flow (RFC 8628 - SmartTube TV Credentials)  
> **Gerekli Skiller:** `reverse-engineer-anything`, `android-cli`, `protocol-reverse-engineering`

---

## 1. Görev Hedefi

Flow Android uygulamasının çatallanarak dahili Google/YouTube hesabıyla eşleşmesi; kullanıcının aboneliklerini, beğenilen videolarını, izleme geçmişini ve kişiselleştirilmiş ana sayfasını doğrudan Flow arayüzüne bağlamak.

---

## 2. Zorunlu Konfigürasyon: Otomatik Güncellemeleri Kapatma

Resmi Flow güncellemelerinin fork üzerindeki değişiklikleri ezmemesi için otomatik güncelleme motoru kapatılmalıdır.

* **Dosya:** `app/build.gradle.kts`
* **İşlem:** `github` flavor altındaki `UPDATER_ENABLED` değerini `false` yap:
```kotlin
productFlavors {
    create("github") {
        dimension = "version"
        isDefault = true
        buildConfigField("Boolean", "UPDATER_ENABLED", "false") // Güncelleme kapalı
    }
}
```

---

## 3. Mimari ve Kimlik Doğrulama Akışı

### A. OAuth 2.0 TV Kimlik Bilgileri
* **Client ID:** `861556708454-d6dlm3lh05idd8npek18k6be8ba3oc68.apps.googleusercontent.com`
* **Client Secret:** `SboVhoG9s0rNafixCSGGKXAT`
* **Auth Endpoint:** `https://oauth2.googleapis.com/device/code`
* **Token Endpoint:** `https://oauth2.googleapis.com/token`
* **Scope:** `http://gdata.youtube.com https://www.googleapis.com/auth/youtube-paid-content`

### B. Akış Mantığı
1. Uygulama `POST /device/code` ile bir `user_code` ve `device_code` alır.
2. Arayüzde kullanıcıya `google.com/device` bağlantısı ve 8 haneli kod gösterilir.
3. Arka planda `POST /token` sorgusu 5 saniyede bir `access_token` ve `refresh_token` gelene kadar yoklar.
4. Token alındığında Android DataStore içine kalıcı olarak kaydedilir.

---

## 4. Flow Çekirdek Entegrasyon Noktaları

### 1. `InnerTube.kt` (HTTP İstek Başlığı)
* **Konum:** `app/src/main/java/io/github/aedev/flow/innertube/InnerTube.kt`
* **Eklenecek:**
```kotlin
var accessToken: String? = null

// ytClient fonksiyonu headers bloğuna:
accessToken?.let { token ->
    append("Authorization", "Bearer $token")
}
```

### 2. InnerTube Browse Endpoint Eşleştirmeleri
Kullanıcı giriş yaptığında `client = YouTubeClient.TVHTML5` ile şu istekler yönlendirilir:
* **Abonelik Akışı:** `browse(browseId = "FEsubscriptions")` -> `SubscriptionFeedRepository.kt` içine beslenir.
* **İzleme Geçmişi:** `browse(browseId = "FEhistory")` -> `HistoryRepository.kt` içine aktarılır.
* **Beğenilen Videolar:** `browse(browseId = "FElike")` -> Kitaplık sekmesine eklenir.
* **Özel Ana Sayfa:** `browse(browseId = "FEwhat_to_watch")` -> `HomeFeedViewModel.kt` beslenir.

---

## 5. Uygulama Kuralları ve Kısıtlamalar

1. **MicroG Gömülmeyecek:** Dahili GmsCore/MicroG entegrasyonu kesinlikle yapılmayacaktır. Tüm iletişim saf HTTP Ktor ile Device Flow üzerinden yürütülecektir.
2. **Kayıpsız Fallback:** Token yoksa veya oturum kapatılmışsa Flow'un mevcut anonim RSS ve ziyaretçi (visitorData) akışı çalışmaya devam edecektir.
3. **Token Yenileme:** Access token süresi dolduğunda (401 veya 3600 sn), `refresh_token` ile arka planda sessizce yenilenecektir.
