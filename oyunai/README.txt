Oyun AI (Fabric 1.21.6)  -  sadece senin gördüğün oyun içi yapay zeka yardımcısı

KURULUM
1) Oyunu bir kez aç. Mod, config/oyunai.txt dosyasını kendisi oluşturur (Prism > instance > Klasör > .minecraft/config).
2) Dosyayı not defteriyle aç, aldığın anahtarı doğru satıra yaz:
     anahtar_gemini=...      (Google Gemini)
     anahtar_anthropic=...   (Claude)
     anahtar_openai=...      (OpenAI ya da uyumlu servis; url_openai satırını da değiştirebilirsin)
   Hangisini kullanacaksan "saglayici=" satırına onun adını yaz (gemini, anthropic, openai, ollama).
3) Oyunda /ai yukle yaz.  Anahtarı komutla girme, sohbet/komut geçmişine yazılır.
Anahtarı kimseyle paylaşma, GitHub'a yükleme.

KULLANIM  (komutlar sunucuya gitmez, cevaplar sadece sana görünür)
 /ai <soru>                 soru sor  (kısayol: /yz)
 /ai tarif <eşya>           tarif panelini aç (eşya adı Türkçe ya da netherite_pickaxe gibi)
 /ai sifirla                konuşma hafızasını sil
 /ai durum                  ayarları göster
 /ai saglayici <ad>         gemini | anthropic | openai | ollama
 /ai yedek <ad|yok>         ana sağlayıcı çalışmazsa (internet yok, limit dolu) bunu dene
 /ai model <ad>             ana sağlayıcının modelini değiştir
 /ai internet ac|kapat      internette arama (Gemini ve Claude)
 /ai kayit ekle <oyuncu>    oyuncunun genel sohbetini dosyaya kaydet
 /ai kayit cikar <oyuncu>
 /ai kayit liste
 /ai kayit oku <oyuncu> [n] son n satırı göster
 /ai ozet <oyuncu>          son 150 satırı yapay zekaya özetlettir

Kayıtlar: config/oyunai/kayit/<oyuncu>.txt
Tarifler oyunun kendi dosyalarından okunur (internet gerekmez). Tarif paneli 25 sn görünür.
Köylü takasları yapay zekanın bilgisine dayanır, yanılabilir. Piglin takas listesi oyun verisinden gelir.

İNTERNETSİZ (YEREL) MODEL - isteğe bağlı
 Bilgisayara Ollama kur (ollama.com), sonra:  ollama pull llama3.2
 config'te yedek=ollama kalırsa, internet yokken ya da limit dolunca otomatik buna geçer.
 Küçük yerel modeller daha zayıftır ve Türkçeyi daha kötü yazar.

SINIRLAR
 - Sohbet kaydı sadece sohbette gördüğün mesajlardır; sunucuya ait kurallara ve gizliliğe saygı göster.
   /ai ozet kullanınca o oyuncunun mesajları yapay zeka servisine gönderilir.
 - Mod hiçbir paket göndermez, oyuna müdahale etmez; yalnızca arayüze yazar.
