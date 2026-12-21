package com.noor.app

/**
 * 80 COCO object classes in English, French, and Arabic for blind navigation.
 */
object CocoLabels {

    data class Label(val en: String, val fr: String, val ar: String)

    private val labels = listOf(
        Label("person", "personne", "شخص"),
        Label("bicycle", "vélo", "دراجة"),
        Label("car", "voiture", "سيارة"),
        Label("motorcycle", "moto", "دراجة نارية"),
        Label("airplane", "avion", "طائرة"),
        Label("bus", "bus", "حافلة"),
        Label("train", "train", "قطار"),
        Label("truck", "camion", "شاحنة"),
        Label("boat", "bateau", "قارب"),
        Label("traffic light", "feu de signalisation", "إشارة مرور"),
        Label("fire hydrant", "borne incendie", "صنبور إطفاء"),
        Label("stop sign", "panneau stop", "علامة قف"),
        Label("parking meter", "horodateur", "عداد وقوف"),
        Label("bench", "banc", "مقعد"),
        Label("bird", "oiseau", "طائر"),
        Label("cat", "chat", "قط"),
        Label("dog", "chien", "كلب"),
        Label("horse", "cheval", "حصان"),
        Label("sheep", "mouton", "خروف"),
        Label("cow", "vache", "بقرة"),
        Label("elephant", "éléphant", "فيل"),
        Label("bear", "ours", "دب"),
        Label("zebra", "zèbre", "حمار وحشي"),
        Label("giraffe", "girafe", "زرافة"),
        Label("backpack", "sac à dos", "حقيبة ظهر"),
        Label("umbrella", "parapluie", "مظلة"),
        Label("handbag", "sac à main", "حقيبة يد"),
        Label("tie", "cravate", "ربطة عنق"),
        Label("suitcase", "valise", "حقيبة سفر"),
        Label("frisbee", "frisbee", "قرص"),
        Label("skis", "skis", "زلاجات"),
        Label("snowboard", "snowboard", "لوح تزلج"),
        Label("sports ball", "ballon", "كرة"),
        Label("kite", "cerf-volant", "طائرة ورقية"),
        Label("baseball bat", "batte", "مضرب"),
        Label("baseball glove", "gant", "قفاز"),
        Label("skateboard", "skateboard", "لوح تزلج"),
        Label("surfboard", "planche de surf", "لوح ركوب الأمواج"),
        Label("tennis racket", "raquette", "مضرب تنس"),
        Label("bottle", "bouteille", "قنينة"),
        Label("wine glass", "verre", "كأس"),
        Label("cup", "tasse", "كوب"),
        Label("fork", "fourchette", "شوكة"),
        Label("knife", "couteau", "سكين"),
        Label("spoon", "cuillère", "ملعقة"),
        Label("bowl", "bol", "وعاء"),
        Label("banana", "banane", "موز"),
        Label("apple", "pomme", "تفاحة"),
        Label("sandwich", "sandwich", "شطيرة"),
        Label("orange", "orange", "برتقالة"),
        Label("broccoli", "brocoli", "بروكلي"),
        Label("carrot", "carotte", "جزر"),
        Label("hot dog", "hot-dog", "هوت دوغ"),
        Label("pizza", "pizza", "بيتزا"),
        Label("donut", "beignet", "دونات"),
        Label("cake", "gâteau", "كعكة"),
        Label("chair", "chaise", "كرسي"),
        Label("couch", "canapé", "أريكة"),
        Label("potted plant", "plante en pot", "نبتة"),
        Label("bed", "lit", "سرير"),
        Label("dining table", "table", "طاولة"),
        Label("toilet", "toilettes", "مرحاض"),
        Label("tv", "télévision", "تلفاز"),
        Label("laptop", "ordinateur", "حاسوب"),
        Label("mouse", "souris", "فأرة"),
        Label("remote", "télécommande", "جهاز تحكم"),
        Label("keyboard", "clavier", "لوحة مفاتيح"),
        Label("cell phone", "téléphone", "هاتف"),
        Label("microwave", "micro-ondes", "ميكروويف"),
        Label("oven", "four", "فرن"),
        Label("toaster", "grille-pain", "محمصة"),
        Label("sink", "évier", "حوض"),
        Label("refrigerator", "réfrigérateur", "ثلاجة"),
        Label("book", "livre", "كتاب"),
        Label("clock", "horloge", "ساعة"),
        Label("vase", "vase", "مزهرية"),
        Label("scissors", "ciseaux", "مقص"),
        Label("teddy bear", "peluche", "دمية"),
        Label("hair drier", "sèche-cheveux", "مجفف شعر"),
        Label("toothbrush", "brosse à dents", "فرشاة أسنان")
    )

    fun name(classId: Int, language: Speaker.Language): String {
        val label = labels.getOrNull(classId) ?: return "object"
        return when (language) {
            Speaker.Language.FRENCH -> label.fr
            Speaker.Language.ARABIC -> label.ar
            Speaker.Language.ENGLISH -> label.en
        }
    }
}
