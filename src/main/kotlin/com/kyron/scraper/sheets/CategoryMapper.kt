package com.kyron.scraper.sheets

import java.util.Locale

data class CanonicalCategory(
    val category: String,
    val subcategory: String,
)

object CategoryMapper {
    private val trLocale = Locale.forLanguageTag("tr-TR")

    fun resolve(rawCategory: String?, productName: String): CanonicalCategory? {
        val combined = listOfNotNull(
            rawCategory?.takeIf { it.isNotBlank() },
            productName.takeIf { it.isNotBlank() },
        ).joinToString(" ")

        if (combined.isBlank()) return null

        val trText = combined.lowercase(trLocale)
        val rootText = combined.lowercase(Locale.ROOT)
        val rawTr = rawCategory?.lowercase(trLocale).orEmpty()

        fun hasAny(vararg keywords: String): Boolean =
            keywords.any { kw -> trText.contains(kw) || rootText.contains(kw) }

        fun hasWord(vararg words: String): Boolean =
            words.any { word ->
                val regex = Regex("(^|[^\\p{L}\\p{N}])${Regex.escape(word)}([^\\p{L}\\p{N}]|$)")
                regex.containsMatchIn(trText) || regex.containsMatchIn(rootText)
            }

        // Evcil Hayvan Ürünleri (önce kontrol edilmeli: tavuklu/somonlu mama çakışmalarını önler)
        if (hasAny("kedi kumu")) return CanonicalCategory("Evcil Hayvan Ürünleri", "Kum")
        if (hasAny("kedi maması", "whiskas", "felix")) return CanonicalCategory("Evcil Hayvan Ürünleri", "Kedi Maması")
        if (hasAny("köpek maması")) return CanonicalCategory("Evcil Hayvan Ürünleri", "Köpek Maması")

        // Bebek Ürünleri (devam sütü -> süt çakışmasını önlemek için önce)
        if (hasAny("bebek bezi", "prima", "sleepy", "molfix")) return CanonicalCategory("Bebek Ürünleri", "Bebek Bezi")
        if (hasAny("baby food", "infant formula", "bebek maması", "devam sütü", "kavanoz mama", "kaşık maması", "aptamil", "hero baby", "hipp")) {
            return CanonicalCategory("Bebek Ürünleri", "Bebek Maması")
        }
        if (hasAny("ıslak mendil")) return CanonicalCategory("Bebek Ürünleri", "Islak Mendil")

        // Temizlik & Ev Gereçleri
        if (hasAny("çamaşır suyu", "domestos")) return CanonicalCategory("Temizlik Ürünleri", "Çamaşır Suyu")
        if (hasAny("çamaşır deterjan", "yumuşatıcı", "ariel", "omo", "persil", "yumoş")) {
            return CanonicalCategory("Temizlik Ürünleri", "Çamaşır Deterjanı")
        }
        if (hasAny("bulaşık", "fairy", "pril", "finish")) return CanonicalCategory("Temizlik Ürünleri", "Bulaşık Deterjanı")
        if (hasAny("oda kokusu")) return CanonicalCategory("Temizlik Ürünleri", "Oda Kokusu")
        if (hasAny("yüzey temizleyici", "cif", "asperox", "deterjan")) {
            return CanonicalCategory("Temizlik Ürünleri", "Yüzey Temizleyici")
        }
        if (hasAny("tuvalet kağıdı", "kağıt havlu", "peçete", "kağıt mendil")) {
            return CanonicalCategory("Ev Gereçleri", "Kağıt Ürünleri")
        }
        if (hasAny("çöp torbası")) return CanonicalCategory("Ev Gereçleri", "Çöp Torbası")
        if (hasAny("alüminyum folyo")) return CanonicalCategory("Ev Gereçleri", "Alüminyum Folyo")
        if (hasAny("streç film")) return CanonicalCategory("Ev Gereçleri", "Streç Film")

        // Kişisel Bakım
        if (hasAny("hair care", "hair conditioner", "şampuan", "saç kremi", "saç bakım", "shampoo")) return CanonicalCategory("Kişisel Bakım", "Şampuan")
        if (hasAny("cleanser", "body milk", "shower gel", "hand wash", "sabun", "duş jeli", "soap")) return CanonicalCategory("Kişisel Bakım", "Sabun")
        if (hasAny("toothpaste", "mouthwash", "toothbrush", "diş macunu", "diş fırçası", "ağız bakım", "colgate", "oral-b", "sensodyne")) {
            return CanonicalCategory("Kişisel Bakım", "Diş Macunu")
        }

        // Bitkisel İçecekler & Sütlü Tatlı & Dondurma (süt/krema/tatlı çakışmalarından önce)
        if (hasAny("oat-based", "almond-based", "soy-based", "plant-based milk", "coconut drink", "badem sütü", "yulaf sütü", "soya sütü", "hindistan cevizi sütü", "fomilk", "alpro", "oatly")) {
            return CanonicalCategory("Bitkisel İçecekler", "Süt Alternatifleri")
        }
        if (hasAny("dondurma", "ice cream", "magnum", "cornetto", "algida")) {
            return CanonicalCategory("Donuk Ürünler", "Dondurma")
        }
        if (hasAny("puding", "sütlaç", "kazandibi", "profiterol", "supangle", "sütlü tatlı")) {
            return CanonicalCategory("Süt Ürünleri", "Sütlü Tatlı")
        }

        // Süt, Peynir & Yumurta
        if (hasAny("peynir", "kaşar", "lor", "labne", "mozzarella", "burrata", "hellim", "tulum", "cheddar", "cheese", "parmesan", "gouda", "brie")) {
            return CanonicalCategory("Süt Ürünleri", "Peynir")
        }
        if (hasAny("yoğurt", "yogurt")) return CanonicalCategory("Süt Ürünleri", "Yoğurt")
        if (hasAny("tereyağ", "sade yağ", "butter")) return CanonicalCategory("Süt Ürünleri", "Tereyağı")
        if (hasAny("krema", "kaymak", "cream") && !hasAny("facial cream")) return CanonicalCategory("Süt Ürünleri", "Krema")
        if (hasAny("ayran")) return CanonicalCategory("Süt Ürünleri", "Ayran")
        if (hasAny("kefir")) return CanonicalCategory("Süt ve Sütlü İçecekler", "Kefir")
        if (hasAny("margarin")) return CanonicalCategory("Yağlar", "Margarin")
        if (hasAny("bıldırcın yumurta")) return CanonicalCategory("Yumurta", "Bıldırcın Yumurtası")
        if (hasAny("yumurta", "egg")) return CanonicalCategory("Yumurta", "Sofralık Yumurta")

        // Kişisel Bakım - Deodorant/Krem (krema/saç kremi kontrolünden sonra)
        if (hasAny("nail polish", "cosmetic", "lip balm", "sunscreen", "facial cream", "anti-perspirant", "hygiene", "mask", "beauty", "deodorant", "parfüm", "tıraş", "güneş kremi", "pamuk", "kulak çubuğu") || hasWord("krem", "ped")) {
            return CanonicalCategory("Kişisel Bakım", "Deodorant")
        }

        // Yağlar & Fındık/Fıstık Ezmesi (fındık/fıstık/zeytin/ezme çakışmalarından önce)
        if (hasAny("zeytinyağı", "ayçiçek yağı", "sıvı yağ", "mısır yağı", "fındık yağı", "susam yağı", "olive oil")) {
            return CanonicalCategory("Kuru Gıda", "Yemeklik Yağlar")
        }
        if (hasAny("fındık ezmesi", "fıstık ezmesi")) {
            return CanonicalCategory("Kuru Gıda", "Kahvaltılık Kuru Ürünler")
        }

        // Donuk Ürünler
        if (hasAny("donuk", "dondurulmuş", "frozen")) {
            return if (hasAny("pizza")) {
                CanonicalCategory("Donuk Ürünler", "Pizza")
            } else {
                CanonicalCategory("Donuk Ürünler", "Donuk Sebze")
            }
        }

        // Fırın - Ekmek (tavuk baget çakışmasından önce "baget ekmek")
        if (hasAny("bread", "baguette", "toast", "flatbread", "baget ekmek", "tost ekmeği", "ekmek", "lavaş")) {
            return CanonicalCategory("Fırın Ürünleri", "Ekmek")
        }

        // Konserve Ton -> Kuru Gıda / Balık Konservesi
        if (hasAny("konserve") && (hasWord("ton") || hasAny("ton balı"))) {
            return CanonicalCategory("Kuru Gıda", "Balık Konservesi")
        }

        // Şarküteri & Et
        if (hasAny("sucuk", "salam", "sosis", "pastırma", "jambon", "füme", "rozbif", "kavurma")) {
            return CanonicalCategory("Et ve Tavuk", "Şarküteri")
        }
        if (hasAny("köfte")) return CanonicalCategory("Et ve Tavuk", "Hazır Köfte")
        if (hasAny("piliç", "tavuk", "hindi", "kanat", "baget")) {
            return CanonicalCategory("Et ve Tavuk", "Tavuk")
        }
        if (hasAny("dana", "kuzu", "kıyma", "antrikot", "bonfile", "kuşbaşı", "sakatat")) {
            return CanonicalCategory("Et ve Tavuk", "Kırmızı Et")
        }
        if (hasAny("balık", "somon", "hamsi", "mezgit", "karides", "deniz ürünü") || hasWord("ton")) {
            return CanonicalCategory("Et ve Tavuk", "Balık ve Deniz Ürünleri")
        }

        // İçecekler (çay/kahve/meyve/su çakışmalarından önce)
        if (hasAny("kombucha")) return CanonicalCategory("Alkolsüz Özel İçecekler", "Kombucha")
        if (hasAny("iced tea", "soğuk çay", "ice tea", "fuse tea")) return CanonicalCategory("Çay ve Kahve İçecekleri", "Soğuk Çay")
        if (hasAny("soğuk kahve", "frappuccino", "xpress")) return CanonicalCategory("Çay ve Kahve İçecekleri", "Soğuk Kahve")
        if (hasAny("enerji içeceği", "energy drink", "monster", "red bull")) {
            return CanonicalCategory("Gazlı İçecekler", "Enerji İçecekleri")
        }
        if (hasAny("fruit nectar", "lemonade", "apple juice", "orange juice", "fruit-based beverage", "meyve suyu", "nektar", "limonata", "juice")) return CanonicalCategory("Meyve Suları", "%100 Meyve Suyu")
        if (hasAny("mineral water", "carbonated water", "sparkling water", "maden suyu", "san pellegrino", "perrier"))  {
            return CanonicalCategory("Su ve Maden Suyu", "Maden Suyu")
        }
        if (hasAny("waters", "drinking water", "kaynak suyu", "içme suyu", "doğal su", "spring water", "evian")) {
            return CanonicalCategory("Su ve Maden Suyu", "Doğal Su")
        } 
        if (hasAny("suyu")) return CanonicalCategory("Meyve Suları", "%100 Meyve Suyu")
        if (hasAny("soda", "soft drink", "beverages", "non-alcoholic beverage", "gazoz", "fanta", "sprite", "schweppes", "tonik")) return CanonicalCategory("Gazlı İçecekler", "Gazoz")
        if (hasAny("cola", "pepsi") || hasWord("kola")) return CanonicalCategory("Gazlı İçecekler", "Kola")

        // Süt (devam sütü ve bitkisel sütlerden sonra)
        if (hasWord("süt", "milk")) return CanonicalCategory("Süt ve Sütlü İçecekler", "Süt")

        // Hazır Yemek & Meze
        if (hasAny("meze", "humus", "haydari", "ezme", "fava", "tarama")) {
            return CanonicalCategory("Hazır Yemek ve Meze", "Mezeler")
        }
        if (hasAny("mantı", "pelmeni")) return CanonicalCategory("Hazır Yemek ve Meze", "Mantı")

        // Kuru Gıda (atıştırmalık, çay/kahve, sos, makarna, bakliyat...)
        if (hasAny("çikolata", "chocolate", "truffle", "draje", "gofrik")) return CanonicalCategory("Kuru Gıda", "Çikolata")
        if (hasAny("bisküvi", "gofret", "kraker", "galeta", "grissini", "kurabiye", "wafer", "biscuit", "cookie")) {
            return CanonicalCategory("Kuru Gıda", "Bisküvi ve Gofret")
        }
        if (hasAny("cracker", "pretzel", "popcorn", "snack", "cips", "patates cipsi", "mısır çerezi", "patlağı", "crisp", "chip")) {
            return CanonicalCategory("Kuru Gıda", "Cips ve Kraker")
        }
        if (hasAny("confectioner", "bonbon", "candies", "gummi", "chewing-gum", "marshmallow", "sakız", "şekerleme", "haribo", "jelibon", "candy")) {
            return CanonicalCategory("Kuru Gıda", "Şekerleme ve Sakız")
        }
        if (hasAny("toz şeker", "küp şeker", "esmer şeker")) return CanonicalCategory("Kuru Gıda", "Şeker")
        if (hasAny("iced coffee", "latte", "cappuccino", "nescafé", "çay", "kahve", "espresso", "filtre kahve", "türk kahvesi", "nescafe", "coffee") || hasWord("tea")) {
            return CanonicalCategory("Kuru Gıda", "Çay, Kahve & İçecek Tozu")
        }
        if (hasAny("mayonnaise", "mayonnaises", "salad dressing", "dressings", "vinegar", "syrup", "şurup", "sos", "ketçap", "mayonez", "hardal", "salça", "sirke", "nar ekşisi", "soya sosu", "pesto", "mustard", "ketchup", "sauce")) {
            return CanonicalCategory("Kuru Gıda", "Soslar")
        }
        if (hasAny("makarna", "spagetti", "erişte", "noodle", "şehriye")) {
            return CanonicalCategory("Kuru Gıda", "Makarna & Hazır Tahıl")
        }
        if (hasWord("pasta") && (rawTr.contains("makarna") || rawTr.contains("tahıl") || rawTr.contains("kuru"))) {
            return CanonicalCategory("Kuru Gıda", "Makarna & Hazır Tahıl")
        }

        // Fırın Ürünleri - Poğaça, Pasta, Tatlı
        if (hasAny("poğaça", "börek", "açma", "simit", "yufka")) return CanonicalCategory("Fırın Ürünleri", "Poğaça")
        if (hasAny("pasta", "kek", "turta")) return CanonicalCategory("Fırın Ürünleri", "Pasta")
        if (hasAny("baklava", "lokum", "helva", "tatlı")) return CanonicalCategory("Fırın Ürünleri", "Tatlı")

        // Kuru Gıda devamı
        if (hasAny("pirinç", "bulgur", "mercimek", "nohut", "fasulye", "bakla", "kinoa", "chia")) {
            return CanonicalCategory("Kuru Gıda", "Bakliyat")
        }
        if (hasWord("un") || hasAny("maya", "kabartma", "vanilin", "nişasta", "irmik")) {
            return CanonicalCategory("Kuru Gıda", "Un ve Fırın Malzemeleri")
        }
        if (hasAny("bouillon", "seasoning", "spice", "herb", "baharat", "karabiber", "kimyon", "kekik", "pul biber", "çeşni", "bulyon") || hasWord("tuz")) {
            return CanonicalCategory("Kuru Gıda", "Baharat ve Çeşni")
        }
        if (hasAny("breakfast cereal", "corn flakes", "cereals and their products", "muesli", "cocoa and hazelnuts", "hazelnut spread", "peanut butter", "jam", "honey", "balı", "reçel", "pekmez", "tahin", "granola", "yulaf", "müsli", "gevrek", "zeytin") || hasWord("bal")) {
            return CanonicalCategory("Kuru Gıda", "Kahvaltılık Kuru Ürünler")
        }
        if (hasAny("kuruyemiş", "fındık", "badem", "ceviz", "fıstık", "çekirdek", "kuru kayısı", "kuş üzümü", "kuru meyve")) {
            return CanonicalCategory("Kuru Gıda", "Kuruyemiş ve Kuru Meyve")
        }
        if (hasAny("çorba", "tarhana", "soup")) return CanonicalCategory("Kuru Gıda", "Hazır Çorba")
        if (hasAny("kurutulmuş")) return CanonicalCategory("Kuru Gıda", "Kurutulmuş Sebze")
        if (hasAny("canned", "pickles", "olives", "konserve", "turşu", "közlenmiş", "garnitür", "salamura")) {
            return CanonicalCategory("Kuru Gıda", "Konserve & Hazır Yemek")
        }

        // Sebze ve Meyve
        if (hasAny("salata", "roka", "marul", "ıspanak", "maydanoz", "yeşillik", "hindiba")) {
            return CanonicalCategory("Sebze ve Meyve", "Paketli Salatalar")
        }
        if (hasAny("domates", "biber", "patlıcan", "brokoli", "karnabahar", "enginar", "sebze")) {
            return CanonicalCategory("Sebze ve Meyve", "Sebzeler")
        }
        if (hasAny("avokado", "mango", "ananas", "meyve")) {
            return CanonicalCategory("Sebze ve Meyve", "Meyveler")
        }

        return null
    }
}
