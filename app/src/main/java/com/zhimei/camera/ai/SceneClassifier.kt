package com.zhimei.camera.ai

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import com.zhimei.camera.camera.FrameConverter

/**
 * 场景分类器 —— 基于 TensorFlow Lite 的场景识别。
 *
 * 使用 MobileNet 系列模型，把 ImageNet 1000 类映射到本项目关心的 5 种场景。
 *
 * ## 与 M1-03 的分工
 * 本类**只负责业务**：ImageNet 类别 → 场景的映射、置信度阈值判定、降级策略。
 * 「加载模型 / GPU 委托 / 缩放归一化 / 推理 / GPU 降级兜底」全部交给 [ModelRunner]，
 * 本类不再自己维护解释器 —— 这样后续人脸、分割、关键点等模型可以共用同一条经过验证的通路。
 *
 * 输入尺寸也不在本类硬编码：模型多大就按多大预处理，换模型无需改这里。
 */
class SceneClassifier(private val context: Context) {

    companion object {
        private const val TAG = "SceneClassifier"

        /** 模型文件名，需放在 `app/src/main/assets/models/` 下（模型资源区，见 docs/模型清单.md） */
        private const val MODEL_FILE = "scene_model.tflite"

        /**
         * 判定为"识别成功"的最低置信度。
         * 低于该值返回 SceneType.UNKNOWN，避免给出无意义的场景结论。
         * 接入真实模型后可按实测准确率微调。
         */
        private const val CONFIDENCE_THRESHOLD = 0.30f
    }

    /**
     * 推理器（M1-03 通用封装）。
     * `null` 表示模型不可用 —— 此时进入降级模式，所有帧返回 UNKNOWN。
     */
    private var runner: ModelRunner? = null

    private val labels = listOf("风景", "建筑", "人像", "静物", "美食")

    /** 模型是否可用。为 false 时 [classifyImage] 直接走降级分支。 */
    private val isModelLoaded: Boolean get() = runner != null

    /**
     * 最近一次推理耗时（毫秒），未推理过时为 -1。
     *
     * 供性能仪表（M1-05）读取：分析线程写入、主线程读取。
     * 此处转发自 [ModelRunner] —— 耗时统计统一由它维护（可见性保证也在那一层）。
     */
    val lastInferenceMs: Long get() = runner?.lastInferenceMs ?: -1L

    /** 降级模式提示只打印一次，避免每帧刷屏 */
    private var mockModeWarned = false

    // ImageNet类别到场景的映射表
    // 风景类：山脉、湖泊、海滩、森林等
    // 建筑类：房屋、教堂、桥梁、摩天大楼等
    // 人像类：人物、运动员、表演者等
    // 静物类：物品、工具、家具等
    // 美食类：食物、饮料、水果等
    private val sceneMapping = mapOf(
        // 风景类 (LANDSCAPE) - 自然景观
        "mountain" to 0, "alp" to 0, "volcano" to 0, "cliff" to 0, "valley" to 0,
        "lake" to 0, "pond" to 0, "river" to 0, "stream" to 0, "waterfall" to 0,
        "beach" to 0, "coast" to 0, "shore" to 0, "ocean" to 0, "sea" to 0,
        "forest" to 0, "woodland" to 0, "jungle" to 0, "meadow" to 0, "field" to 0,
        "desert" to 0, "canyon" to 0, "gorge" to 0, "island" to 0, "peninsula" to 0,
        "glacier" to 0, "iceberg" to 0, "tundra" to 0, "savanna" to 0, "prairie" to 0,
        "sunset" to 0, "sunrise" to 0, "sky" to 0, "cloud" to 0, "rainbow" to 0,
        "snow" to 0, "ice" to 0, "frost" to 0, "mist" to 0, "fog" to 0,
        "garden" to 0, "park" to 0, "nature" to 0, "landscape" to 0, "scenery" to 0,

        // 建筑类 (ARCHITECTURE) - 人造建筑
        "house" to 1, "building" to 1, "skyscraper" to 1, "tower" to 1, "castle" to 1,
        "church" to 1, "cathedral" to 1, "temple" to 1, "mosque" to 1, "synagogue" to 1,
        "bridge" to 1, "dam" to 1, "tunnel" to 1, "road" to 1, "highway" to 1,
        "palace" to 1, "mansion" to 1, "villa" to 1, "cottage" to 1, "cabin" to 1,
        "barn" to 1, "garage" to 1, "shed" to 1, "warehouse" to 1, "factory" to 1,
        "school" to 1, "university" to 1, "library" to 1, "museum" to 1, "hospital" to 1,
        "hotel" to 1, "restaurant" to 1, "store" to 1, "shop" to 1, "market" to 1,
        "stadium" to 1, "arena" to 1, "theater" to 1, "cinema" to 1, "auditorium" to 1,
        "monument" to 1, "memorial" to 1, "fountain" to 1, "statue" to 1, "sculpture" to 1,
        "city" to 1, "town" to 1, "village" to 1, "neighborhood" to 1, "district" to 1,
        "street" to 1, "avenue" to 1, "boulevard" to 1, "lane" to 1, "alley" to 1,
        "square" to 1, "plaza" to 1, "parking" to 1, "garage" to 1, "lot" to 1,

        // 人像类 (PORTRAIT) - 人物相关
        "person" to 2, "man" to 2, "woman" to 2, "child" to 2, "baby" to 2,
        "boy" to 2, "girl" to 2, "teenager" to 2, "adult" to 2, "elderly" to 2,
        "athlete" to 2, "player" to 2, "sportsman" to 2, "sportswoman" to 2, "competitor" to 2,
        "dancer" to 2, "singer" to 2, "musician" to 2, "actor" to 2, "actress" to 2,
        "performer" to 2, "entertainer" to 2, "artist" to 2, "painter" to 2, "sculptor" to 2,
        "worker" to 2, "employee" to 2, "employer" to 2, "manager" to 2, "executive" to 2,
        "doctor" to 2, "nurse" to 2, "teacher" to 2, "professor" to 2, "student" to 2,
        "soldier" to 2, "officer" to 2, "police" to 2, "firefighter" to 2, "pilot" to 2,
        "chef" to 2, "cook" to 2, "waiter" to 2, "waitress" to 2, "bartender" to 2,
        "farmer" to 2, "gardener" to 2, "mechanic" to 2, "plumber" to 2, "electrician" to 2,
        "face" to 2, "head" to 2, "body" to 2, "hand" to 2, "foot" to 2,
        "eye" to 2, "nose" to 2, "mouth" to 2, "ear" to 2, "hair" to 2,
        "smile" to 2, "laugh" to 2, "cry" to 2, "frown" to 2, "expression" to 2,
        "portrait" to 2, "selfie" to 2, "photo" to 2, "picture" to 2, "image" to 2,
        "crowd" to 2, "group" to 2, "family" to 2, "couple" to 2, "pair" to 2,
        "wedding" to 2, "ceremony" to 2, "party" to 2, "celebration" to 2, "festival" to 2,

        // 静物类 (STILL_LIFE) - 物品和工具
        "chair" to 3, "table" to 3, "desk" to 3, "sofa" to 3, "couch" to 3,
        "bed" to 3, "dresser" to 3, "cabinet" to 3, "shelf" to 3, "bookcase" to 3,
        "lamp" to 3, "light" to 3, "candle" to 3, "lantern" to 3, "torch" to 3,
        "clock" to 3, "watch" to 3, "calendar" to 3, "mirror" to 3, "picture" to 3,
        "painting" to 3, "drawing" to 3, "photograph" to 3, "poster" to 3, "print" to 3,
        "vase" to 3, "bowl" to 3, "plate" to 3, "cup" to 3, "mug" to 3,
        "bottle" to 3, "jar" to 3, "can" to 3, "box" to 3, "container" to 3,
        "bag" to 3, "purse" to 3, "wallet" to 3, "backpack" to 3, "suitcase" to 3,
        "book" to 3, "magazine" to 3, "newspaper" to 3, "document" to 3, "paper" to 3,
        "pen" to 3, "pencil" to 3, "marker" to 3, "crayon" to 3, "brush" to 3,
        "computer" to 3, "laptop" to 3, "tablet" to 3, "phone" to 3, "smartphone" to 3,
        "television" to 3, "radio" to 3, "stereo" to 3, "speaker" to 3, "headphone" to 3,
        "camera" to 3, "binoculars" to 3, "microscope" to 3, "telescope" to 3, "magnifier" to 3,
        "tool" to 3, "hammer" to 3, "saw" to 3, "drill" to 3, "wrench" to 3,
        "knife" to 3, "scissors" to 3, "blade" to 3, "sword" to 3, "dagger" to 3,
        "gun" to 3, "rifle" to 3, "pistol" to 3, "weapon" to 3, "firearm" to 3,
        "toy" to 3, "doll" to 3, "teddy" to 3, "bear" to 3, "stuffed" to 3,
        "game" to 3, "puzzle" to 3, "board" to 3, "card" to 3, "dice" to 3,
        "instrument" to 3, "guitar" to 3, "piano" to 3, "violin" to 3, "drum" to 3,
        "sports" to 3, "ball" to 3, "bat" to 3, "racket" to 3, "club" to 3,
        "bicycle" to 3, "motorcycle" to 3, "car" to 3, "truck" to 3, "bus" to 3,
        "boat" to 3, "ship" to 3, "airplane" to 3, "helicopter" to 3, "train" to 3,
        "flower" to 3, "plant" to 3, "tree" to 3, "bush" to 3, "grass" to 3,
        "rock" to 3, "stone" to 3, "gem" to 3, "jewel" to 3, "crystal" to 3,
        "metal" to 3, "gold" to 3, "silver" to 3, "copper" to 3, "iron" to 3,
        "wood" to 3, "plastic" to 3, "glass" to 3, "ceramic" to 3, "porcelain" to 3,
        "fabric" to 3, "cloth" to 3, "cotton" to 3, "silk" to 3, "wool" to 3,
        "leather" to 3, "rubber" to 3, "foam" to 3, "sponge" to 3, "cotton" to 3,

        // 美食类 (FOOD) - 食物和饮料
        "food" to 4, "meal" to 4, "dish" to 4, "plate" to 4, "serving" to 4,
        "breakfast" to 4, "lunch" to 4, "dinner" to 4, "supper" to 4, "brunch" to 4,
        "snack" to 4, "appetizer" to 4, "entree" to 4, "dessert" to 4, "treat" to 4,
        "bread" to 4, "toast" to 4, "bagel" to 4, "muffin" to 4, "croissant" to 4,
        "cake" to 4, "pie" to 4, "pastry" to 4, "cookie" to 4, "biscuit" to 4,
        "candy" to 4, "chocolate" to 4, "sugar" to 4, "sweet" to 4, "confection" to 4,
        "fruit" to 4, "apple" to 4, "banana" to 4, "orange" to 4, "grape" to 4,
        "strawberry" to 4, "blueberry" to 4, "raspberry" to 4, "blackberry" to 4, "berry" to 4,
        "lemon" to 4, "lime" to 4, "grapefruit" to 4, "tangerine" to 4, "citrus" to 4,
        "peach" to 4, "plum" to 4, "cherry" to 4, "apricot" to 4, "nectarine" to 4,
        "melon" to 4, "watermelon" to 4, "cantaloupe" to 4, "honeydew" to 4, "muskmelon" to 4,
        "pineapple" to 4, "mango" to 4, "papaya" to 4, "kiwi" to 4, "passion" to 4,
        "vegetable" to 4, "carrot" to 4, "potato" to 4, "tomato" to 4, "onion" to 4,
        "garlic" to 4, "pepper" to 4, "cucumber" to 4, "lettuce" to 4, "cabbage" to 4,
        "broccoli" to 4, "cauliflower" to 4, "spinach" to 4, "kale" to 4, "greens" to 4,
        "corn" to 4, "pea" to 4, "bean" to 4, "lentil" to 4, "soybean" to 4,
        "mushroom" to 4, "truffle" to 4, "fungus" to 4, "toadstool" to 4, "mycelium" to 4,
        "meat" to 4, "beef" to 4, "pork" to 4, "lamb" to 4, "veal" to 4,
        "chicken" to 4, "turkey" to 4, "duck" to 4, "goose" to 4, "poultry" to 4,
        "fish" to 4, "salmon" to 4, "tuna" to 4, "cod" to 4, "trout" to 4,
        "shrimp" to 4, "crab" to 4, "lobster" to 4, "clam" to 4, "oyster" to 4,
        "egg" to 4, "omelet" to 4, "scramble" to 4, "boil" to 4, "fry" to 4,
        "cheese" to 4, "butter" to 4, "cream" to 4, "milk" to 4, "yogurt" to 4,
        "ice" to 4, "cream" to 4, "gelato" to 4, "sorbet" to 4, "frozen" to 4,
        "soup" to 4, "stew" to 4, "broth" to 4, "chowder" to 4, "bisque" to 4,
        "salad" to 4, "coleslaw" to 4, "slaw" to 4, "greens" to 4, "dressing" to 4,
        "sandwich" to 4, "burger" to 4, "hotdog" to 4, "wrap" to 4, "taco" to 4,
        "pizza" to 4, "pasta" to 4, "noodle" to 4, "spaghetti" to 4, "macaroni" to 4,
        "rice" to 4, "sushi" to 4, "roll" to 4, "maki" to 4, "nigiri" to 4,
        "dumpling" to 4, "wonton" to 4, "gyoza" to 4, "pierogi" to 4, "empanada" to 4,
        "cake" to 4, "cupcake" to 4, "muffin" to 4, "scone" to 4, "biscuit" to 4,
        "donut" to 4, "doughnut" to 4, "cruller" to 4, "fritter" to 4, "beignet" to 4,
        "waffle" to 4, "pancake" to 4, "crepe" to 4, "french" to 4, "toast" to 4,
        "cereal" to 4, "oatmeal" to 4, "porridge" to 4, "gruel" to 4, "congee" to 4,
        "coffee" to 4, "tea" to 4, "espresso" to 4, "latte" to 4, "cappuccino" to 4,
        "juice" to 4, "smoothie" to 4, "shake" to 4, "milkshake" to 4, "frappe" to 4,
        "soda" to 4, "pop" to 4, "cola" to 4, "lemonade" to 4, "limeade" to 4,
        "water" to 4, "sparkling" to 4, "mineral" to 4, "spring" to 4, "tap" to 4,
        "beer" to 4, "wine" to 4, "champagne" to 4, "cocktail" to 4, "martini" to 4,
        "alcohol" to 4, "liquor" to 4, "spirit" to 4, "whiskey" to 4, "vodka" to 4,
        "rum" to 4, "gin" to 4, "tequila" to 4, "brandy" to 4, "cognac" to 4,
        "cooking" to 4, "baking" to 4, "frying" to 4, "grilling" to 4, "roasting" to 4,
        "recipe" to 4, "ingredient" to 4, "spice" to 4, "herb" to 4, "seasoning" to 4,
        "salt" to 4, "pepper" to 4, "sugar" to 4, "flour" to 4, "oil" to 4,
        "vinegar" to 4, "sauce" to 4, "ketchup" to 4, "mustard" to 4, "mayonnaise" to 4
    )

    // ImageNet类别名称列表（部分常用类别）
    private val imagenetLabels = listOf(
        "tench", "goldfish", "great white shark", "tiger shark", "hammerhead",
        "electric ray", "stingray", "cock", "hen", "ostrich",
        "brambling", "goldfinch", "house finch", "junco", "indigo bunting",
        "robin", "bulbul", "jay", "magpie", "chickadee",
        "water ouzel", "kite", "bald eagle", "vulture", "great grey owl",
        "European fire salamander", "newt", "eft", "spotted salamander", "axolotl",
        "bullfrog", "tree frog", "tailed frog", "loggerhead", "leatherback turtle",
        "mud turtle", "terrapin", "box turtle", "banded gecko", "common iguana",
        "American chameleon", "whiptail", "agama", "frilled lizard", "alligator lizard",
        "Gila monster", "green lizard", "African chameleon", "Komodo dragon", "African crocodile",
        "American alligator", "triceratops", "thunder snake", "ringneck snake", "hognose snake",
        "green snake", "king snake", "garter snake", "water snake", "vine snake",
        "night snake", "boa constrictor", "rock python", "Indian cobra", "green mamba",
        "sea snake", "horned viper", "diamondback", "sidewinder", "trilobite",
        "harvestman", "scorpion", "black and gold garden spider", "barn spider", "garden spider",
        "black widow", "tarantula", "wolf spider", "tick", "centipede",
        "black grouse", "ptarmigan", "ruffed grouse", "prairie chicken", "peacock",
        "quail", "partridge", "African grey", "macaw", "sulphur-crested cockatoo",
        "lorikeet", "coucal", "bee eater", "hornbill", "hummingbird",
        "jacamar", "toucan", "drake", "red-breasted merganser", "goose",
        "black swan", "tusker", "echidna", "platypus", "wallaby",
        "koala", "wombat", "jellyfish", "sea anemone", "brain coral",
        "flatworm", "nematode", "conch", "snail", "slug",
        "sea slug", "chiton", "chambered nautilus", "Dungeness crab", "rock crab",
        "fiddler crab", "king crab", "American lobster", "spiny lobster", "crayfish",
        "hermit crab", "isopod", "white stork", "black stork", "spoonbill",
        "flamingo", "little blue heron", "American egret", "bittern", "crane",
        "limpkin", "European gallinule", "American coot", "bustard", "ruddy turnstone",
        "red-backed sandpiper", "redshank", "dowitcher", "oystercatcher", "pelican",
        "king penguin", "albatross", "grey whale", "killer whale", "dugong",
        "sea lion", "Chihuahua", "Japanese spaniel", "Maltese dog", "Pekinese",
        "Shih-Tzu", "Blenheim spaniel", "papillon", "toy terrier", "Rhodesian ridgeback",
        "Afghan hound", "basset", "beagle", "bloodhound", "bluetick",
        "black-and-tan coonhound", "Walker hound", "English foxhound", "redbone", "borzoi",
        "Irish wolfhound", "Italian greyhound", "whippet", "Ibizan hound", "Norwegian elkhound",
        "otterhound", "Saluki", "Scottish deerhound", "Weimaraner", "Staffordshire bullterrier",
        "American Staffordshire terrier", "Bedlington terrier", "Border terrier", "Kerry blue terrier",
        "Irish terrier",
        "Norfolk terrier", "Norwich terrier", "Yorkshire terrier", "wire-haired fox terrier",
        "Lakeland terrier",
        "Sealyham terrier", "Airedale", "cairn", "Australian terrier", "Dandie Dinmont",
        "Boston bull", "miniature schnauzer", "giant schnauzer", "standard schnauzer",
        "Scotch terrier",
        "Tibetan terrier", "silky terrier", "soft-coated wheaten terrier", "West Highland white terrier",
        "Lhasa",
        "flat-coated retriever", "curly-coated retriever", "golden retriever", "Labrador retriever",
        "Chesapeake Bay retriever",
        "German short-haired pointer", "vizsla", "English setter", "Irish setter", "Gordon setter",
        "Brittany spaniel", "clumber", "English springer", "Welsh springer spaniel",
        "cocker spaniel",
        "Sussex spaniel", "Irish water spaniel", "kuvasz", "schipperke", "groenendael",
        "malinois", "briard", "kelpie", "komondor", "Old English sheepdog",
        "Shetland sheepdog", "collie", "Border collie", "Bouvier des Flandres", "Rottweiler",
        "German shepherd", "Doberman", "miniature pinscher", "Greater Swiss Mountain dog",
        "Bernese mountain dog",
        "Appenzeller", "EntleBucher", "boxer", "bull mastiff", "Tibetan mastiff",
        "French bulldog", "Great Dane", "Saint Bernard", "Eskimo dog", "malamute",
        "Siberian husky", "dalmatian", "affenpinscher", "basenji", "pug",
        "Leonberg", "Newfoundland", "Great Pyrenees", "Samoyed", "Pomeranian",
        "chow", "keeshond", "Brabancon griffon", "Pembroke", "Cardigan",
        "toy poodle", "miniature poodle", "standard poodle", "Mexican hairless", "timber wolf",
        "white wolf", "red wolf", "coyote", "dingo", "dhole",
        "African hunting dog", "hyena", "red fox", "kit fox", "Arctic fox",
        "grey fox", "tabby", "tiger cat", "Persian cat", "Siamese cat",
        "Egyptian cat", "cougar", "lynx", "leopard", "snow leopard",
        "jaguar", "lion", "tiger", "cheetah", "brown bear",
        "American black bear", "ice bear", "sloth bear", "mongoose", "meerkat",
        "tiger beetle", "ladybug", "ground beetle", "longhorn beetle", "leaf beetle",
        "dung beetle", "rhinoceros beetle", "weevil", "fly", "bee",
        "ant", "grasshopper", "cricket", "stick insect", "cockroach",
        "mantis", "cicada", "leafhopper", "lacewing", "dragonfly",
        "damselfly", "admiral", "ringlet", "monarch", "cabbage butterfly",
        "sulphur", "lycaenid", "starfish", "sea urchin", "sea cucumber",
        "wood rabbit", "hare", "Angora", "hamster", "porcupine",
        "fox squirrel", "marmot", "beaver", "guinea pig", "sorrel",
        "zebra", "hog", "wild boar", "warthog", "hippopotamus",
        "ox", "water buffalo", "bison", "ram", "bighorn",
        "ibex", "hartebeest", "impala", "gazelle", "Arabian camel",
        "llama", "weasel", "mink", "polecat", "black-footed ferret",
        "otter", "skunk", "badger", "armadillo", "three-toed sloth",
        "orangutan", "gorilla", "chimpanzee", "gibbon", "siamang",
        "guenon", "patas", "baboon", "macaque", "langur",
        "colobus", "proboscis monkey", "marmoset", "capuchin", "howler monkey",
        "titi", "spider monkey", "squirrel monkey", "Madagascar cat", "indri",
        "Indian elephant", "African elephant", "lesser panda", "giant panda", "barracouta",
        "eel", "coho", "rock beauty", "anemone fish", "sturgeon",
        "gar", "lionfish", "puffer", "abacus", "abaya",
        "academic gown", "accordion", "acoustic guitar", "aircraft carrier", "airliner",
        "airship", "altar", "ambulance", "amphibian", "analog clock",
        "apiary", "apron", "ashcan", "assault rifle", "backpack",
        "bakery", "balance beam", "balloon", "ballpoint", "Band Aid",
        "banjo", "bannister", "barbell", "barber chair", "barbershop",
        "barn", "barometer", "barrel", "barrow", "baseball",
        "basketball", "bassinet", "bassoon", "bathing cap", "bath towel",
        "bathtub", "beach wagon", "beacon", "beaker", "bearskin",
        "beer bottle", "beer glass", "bell cote", "bib", "bicycle-built-for-two",
        "bikini", "binder", "binoculars", "birdhouse", "boathouse",
        "bobsled", "bolo tie", "bonnet", "bookcase", "bookshop",
        "bottlecap", "bow", "bow tie", "brass", "brassiere",
        "breakwater", "breastplate", "broom", "bucket", "buckle",
        "bulletproof vest", "bullet train", "butcher shop", "cab", "caldron",
        "candle", "cannon", "canoe", "can opener", "cardigan",
        "car mirror", "carousel", "carpenter's kit", "carton", "car wheel",
        "cash machine", "cassette", "cassette player", "castle", "catamaran",
        "CD player", "cello", "cellular telephone", "chain", "chainlink fence",
        "chain mail", "chain saw", "chest", "chiffonier", "chime",
        "china cabinet", "Christmas stocking", "church", "cinema", "cleaver",
        "cliff dwelling", "cloak", "clog", "cocktail shaker", "coffee mug",
        "coffeepot", "coil", "combination lock", "computer keyboard", "confectionery",
        "container ship", "convertible", "corkscrew", "cornet", "cowboy boot",
        "cowboy hat", "cradle", "crane", "crash helmet", "crate",
        "crib", "Crock Pot", "croquet ball", "crutch", "cuirass",
        "dam", "desk", "desktop computer", "dial telephone", "diaper",
        "digital clock", "digital watch", "dining table", "dishrag", "dishwasher",
        "disk brake", "dock", "dogsled", "dome", "doormat",
        "drilling platform", "drum", "drumstick", "dumbbell", "Dutch oven",
        "electric fan", "electric guitar", "electric locomotive", "entertainment center", "envelope",
        "espresso maker", "face powder", "feather boa", "file", "fireboat",
        "fire engine", "fire screen", "flagpole", "flute", "folding chair",
        "football helmet", "forklift", "fountain", "fountain pen", "four-poster",
        "freight car", "French horn", "frying pan", "fur coat", "garbage truck",
        "gasmask", "gas pump", "goblet", "go-kart", "golf ball",
        "golfcart", "gondola", "gong", "gown", "grand piano",
        "greenhouse", "grille", "grocery store", "guillotine", "hair slide",
        "hair spray", "half track", "hammer", "hamper", "hand blower",
        "hand-held computer", "handkerchief", "hard disc", "harmonica", "harp",
        "harvester", "hatchet", "holster", "home theater", "honeycomb",
        "hook", "hoopskirt", "horizontal bar", "horse cart", "hourglass",
        "iPod", "iron", "jack-o'-lantern", "jean", "jeep",
        "jersey", "jigsaw puzzle", "jinrikisha", "joystick", "kimono",
        "knee pad", "knot", "lab coat", "ladle", "lampshade",
        "laptop", "lawn mower", "lens cap", "letter opener", "library",
        "lifeboat", "lighter", "limousine", "liner", "lipstick",
        "Loafer", "lotion", "loudspeaker", "loupe", "lumbermill",
        "magnetic compass", "mailbag", "mailbox", "maillot", "maillot tank suit",
        "manhole cover", "maraca", "marimba", "mask", "matchstick",
        "maypole", "maze", "measuring cup", "medicine chest", "megalith",
        "microphone", "microwave", "military uniform", "milk can", "minibus",
        "miniskirt", "minivan", "missile", "mitten", "mixing bowl",
        "mobile home", "Model T", "modem", "monastery", "monitor",
        "moped", "mortar", "mortarboard", "mosque", "mosquito net",
        "motor scooter", "mountain bike", "mountain tent", "mouse", "mousetrap",
        "moving van", "muzzle", "nail", "neck brace", "necklace",
        "nipple", "notebook", "obelisk", "oboe", "ocarina",
        "odometer", "oil filter", "organ", "oscilloscope", "overskirt",
        "oxcart", "oxygen mask", "packet", "paddle", "paddlewheel",
        "padlock", "paintbrush", "pajama", "palace", "panpipe",
        "paper towel", "parachute", "parallel bars", "park bench", "parking meter",
        "passenger car", "patio", "pay-phone", "pedestal", "pencil box",
        "pencil sharpener", "perfume", "Petri dish", "photocopier", "pick",
        "pickelhaube", "picket fence", "pickup", "pier", "piggy bank",
        "pill bottle", "pillow", "ping-pong ball", "pinwheel", "pirate",
        "pitcher", "plane", "planetarium", "plastic bag", "plate rack",
        "plow", "plunger", "Polaroid camera", "pole", "police van",
        "poncho", "pool table", "pop bottle", "pot", "potter's wheel",
        "power drill", "prayer rug", "printer", "prison", "projectile",
        "projector", "puck", "punching bag", "purse", "quill",
        "quilt", "racer", "racket", "radiator", "radio",
        "radio telescope", "rain barrel", "recreational vehicle", "reel", "reflex camera",
        "refrigerator", "remote control", "restaurant", "revolver", "rifle",
        "rocking chair", "rotisserie", "rubber eraser", "rugby ball", "rule",
        "running shoe", "safe", "safety pin", "salt shaker", "sandal",
        "sarong", "sax", "scabbard", "scale", "school bus",
        "schooner", "scoreboard", "screen", "screw", "screwdriver",
        "seat belt", "sewing machine", "shield", "shoe shop", "shoji",
        "shopping basket", "shopping cart", "shovel", "shower cap", "shower curtain",
        "ski", "ski mask", "sleeping bag", "slide rule", "sliding door",
        "slot", "snorkel", "snowmobile", "snowplow", "soap dispenser",
        "soccer ball", "sock", "solar dish", "sombrero", "soup bowl",
        "space bar", "space heater", "space shuttle", "spatula", "speedboat",
        "spider web", "spindle", "sports car", "spotlight", "stage",
        "steam locomotive", "steel arch bridge", "steel drum", "stethoscope", "stole",
        "stone wall", "stopwatch", "stove", "strainer", "streetcar",
        "stretcher", "studio couch", "stupa", "submarine", "suit",
        "sundial", "sunglass", "sunglasses", "sunscreen", "suspension bridge",
        "swab", "sweatshirt", "swimming trunks", "swing", "switch",
        "syringe", "table lamp", "tank", "tape player", "teapot",
        "teddy", "television", "tennis ball", "thatch", "theater curtain",
        "thimble", "thresher", "throne", "tile roof", "toast",
        "tobacco shop", "toilet seat", "torch", "totem pole", "tow truck",
        "toyshop", "tractor", "trailer truck", "tray", "trench coat",
        "tricycle", "trimaran", "tripod", "triumphal arch", "trolleybus",
        "trombone", "tub", "turnstile", "typewriter keyboard", "umbrella",
        "unicycle", "upright", "vacuum", "vase", "vault",
        "velvet", "vending machine", "vestment", "viaduct", "violin",
        "volleyball", "waffle iron", "wall clock", "wallet", "wardrobe",
        "warplane", "washbasin", "washer", "water bottle", "water jug",
        "water tower", "whiskey jug", "whistle", "wig", "window screen",
        "window shade", "Windsor tie", "wine bottle", "wing", "wok",
        "wooden spoon", "wool", "worm fence", "wreck", "yawl",
        "yurt", "website", "comic book", "crossword puzzle", "street sign",
        "traffic light", "book jacket", "menu", "plate", "guacamole",
        "consomme", "hot pot", "trifle", "ice cream", "ice lolly",
        "French loaf", "bagel", "pretzel", "cheeseburger", "hotdog",
        "mashed potato", "head cabbage", "broccoli", "cauliflower", "zucchini",
        "spaghetti squash", "acorn squash", "butternut squash", "cucumber", "artichoke",
        "bell pepper", "cardoon", "mushroom", "Granny Smith", "strawberry",
        "orange", "lemon", "fig", "pineapple", "banana",
        "jackfruit", "custard apple", "pomegranate", "hay", "carbonara",
        "chocolate sauce", "dough", "meat loaf", "pizza", "potpie",
        "burrito", "red wine", "espresso", "cup", "eggnog",
        "alp", "bubble", "cliff", "coral reef", "geyser",
        "lakeside", "promontory", "sandbar", "seashore", "valley",
        "volcano", "ballplayer", "groom", "scuba diver", "rapeseed",
        "daisy", "yellow lady's slipper", "corn", "acorn", "hip",
        "buckeye", "coral fungus", "agaric", "gyromitra", "stinkhorn",
        "earthstar", "hen-of-the-woods", "bolete", "ear", "toilet tissue"
    )

    /**
     * 初始化分类器。
     *
     * **始终返回 `true`**：模型不可用不算初始化失败，而是进入降级模式
     * （所有帧返回 UNKNOWN，不干扰用户手动调节）。这样相机本身的功能不受影响。
     */
    fun initialize(): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "初始化场景分类器: 模型=$MODEL_FILE, 置信度阈值=$CONFIDENCE_THRESHOLD")

        // 模型加载、GPU 委托与降级兜底全部交给 ModelRunner（M1-03）
        val loaded = ModelRunner.load(context, MODEL_FILE)
        runner = loaded

        if (loaded == null) {
            Log.w(
                TAG,
                "模型 $MODEL_FILE 不可用，场景识别进入降级模式：所有帧返回 UNKNOWN，" +
                        "下游不会套用任何场景参数（这是预期行为，不是故障）。" +
                        "排查：确认 app/src/main/assets/models/ 下已放入该模型"
            )
        } else {
            Log.i(TAG, "场景分类器就绪（真实模型），耗时=${SystemClock.elapsedRealtime() - startedAt}ms")
        }
        return true
    }

    /**
     * 分析 ImageProxy 图像，返回场景结果。
     *
     * 返回 `null` 表示本帧分析未成功（图像转换失败或推理异常），调用方应跳过本帧。
     * 模型不可用时返回 UNKNOWN（而非 null），以区分"识别不出"与"处理失败"。
     */
    fun analyzeImage(imageProxy: ImageProxy): SceneResult? {
        val startedAt = SystemClock.elapsedRealtime()
        // ★ 位图在 try **之外**声明、在 finally 里回收（2026-09-23 体检 🟠-B2）：
        //   若在 try 内声明，异常时 catch 作用域拿不到它 → 整帧位图（可达 MB 级）无人回收；
        //   而这里是每 500ms 触发一次的高频路径，连续几帧异常就会叠加几十 MB 堆占用。
        var bitmap: Bitmap? = null
        return try {
            // ★ 先判模型、再解码（2026-09-19 体检雷 3 修复）
            // 旧实现在这里无条件把整帧转成 Bitmap，进 classifyImage 后才发现"模型没加载"，
            // 于是把刚解出来的位图直接丢弃 —— 每帧白做一次全尺寸 YUV 解码，白耗性能与电量；
            // 接入真实模型后更会退化成"每帧解码两次"，性能腰斩。故提前到解码之前判断。
            if (!isModelLoaded) {
                Log.v(TAG, "模型未加载，直接返回 UNKNOWN（已跳过整帧解码）")
                return simulateClassification()
            }

            // 将 ImageProxy 转换为 Bitmap（统一走 FrameConverter，不再各写一份）
            bitmap = FrameConverter.imageProxyToBitmap(imageProxy)
            val bmp = bitmap
            if (bmp == null) {
                Log.e(TAG, "图像转换失败: ${imageProxy.width}x${imageProxy.height}, " +
                        "planes=${imageProxy.planes.size}")
                return null
            }

            // 进行分类
            val result = classifyImage(bmp)

            val resultText = if (result == null) {
                "null"
            } else {
                "${result.sceneType.displayName}(${result.getConfidencePercent()}%)"
            }
            Log.v(TAG, "单帧分析结束: 耗时=${SystemClock.elapsedRealtime() - startedAt}ms, 结果=$resultText")
            result
        } catch (e: Throwable) {
            Log.e(TAG, "图像分析失败（耗时=${SystemClock.elapsedRealtime() - startedAt}ms）", e)
            null
        } finally {
            // 正常返回 / 提前 return / 异常，三条路径都在这里回收
            val b = bitmap
            if (b != null && !b.isRecycled) b.recycle()
        }
    }

    /**
     * 对Bitmap进行分类
     */
    private fun classifyImage(bitmap: Bitmap): SceneResult? {
        val startedAt = SystemClock.elapsedRealtime()
        return try {
            // 模型不可用则走降级模式（返回 UNKNOWN，不干扰用户手动调节）
            val runnerRef = runner ?: return simulateClassification()

            Log.v(TAG, "开始分类: 输入 ${bitmap.width}x${bitmap.height}, 模型输入=${runnerRef.inputSpec}")

            // ★ 缩放 / 通道转换 / 归一化 / 推理 / GPU 降级兜底，全部交给 ModelRunner（M1-03）。
            // 旧实现在这里自己写了约 50 行预处理，且每帧都 new 一个 ByteBuffer 与 IntArray；
            // 输入尺寸还硬编码成 224 —— 换模型就会静默出错。现已全部删除。
            val results = runnerRef.runImage(bitmap)
            if (results == null) {
                Log.e(TAG, "推理未成功（具体原因见 ModelRunner 日志），本帧放弃")
                return null
            }

            // 输出长度必须与标签表配套，否则下面的下标映射会错位甚至越界
            if (results.size < imagenetLabels.size) {
                Log.e(TAG, "模型输出长度 ${results.size} 小于标签表 ${imagenetLabels.size}，" +
                        "二者不配套（当前标签为 ImageNet 1000 类），本帧放弃")
                return null
            }

            // 找到置信度最高的前5个类别（限定在标签表范围内比较）
            val top5Indices = (0 until imagenetLabels.size).sortedByDescending { results[it] }.take(5)

            // 将ImageNet类别映射到我们的5种场景
            val sceneScores = FloatArray(5) // 0:风景, 1:建筑, 2:人像, 3:静物, 4:美食

            for (idx in top5Indices) {
                if (idx < imagenetLabels.size) {
                    val label = imagenetLabels[idx]
                    val sceneIndex = sceneMapping[label]
                    if (sceneIndex != null) {
                        sceneScores[sceneIndex] += results[idx]
                    }
                }
            }

            // 找到得分最高的场景
            val maxSceneIndex = sceneScores.indices.maxByOrNull { sceneScores[it] } ?: -1
            val confidence = sceneScores[maxSceneIndex]

            Log.d(TAG, "场景识别结果: ${labels[maxSceneIndex]} (${(confidence * 100).toInt()}%), " +
                    "推理耗时=${runnerRef.lastInferenceMs}ms（模式=${runnerRef.computeUnit}）, " +
                    "分类总耗时=${SystemClock.elapsedRealtime() - startedAt}ms")
            Log.v(TAG, "Top5类别: ${top5Indices.map { "${imagenetLabels[it]}(${(results[it] * 100).toInt()}%)" }}")

            if (maxSceneIndex >= 0 && confidence >= CONFIDENCE_THRESHOLD) {
                val sceneType = SceneType.fromIndex(maxSceneIndex)
                SceneResult(sceneType, confidence)
            } else {
                Log.d(TAG, "最高置信度 $confidence 低于阈值 $CONFIDENCE_THRESHOLD，判定为未知场景")
                SceneResult(SceneType.UNKNOWN, confidence)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "图像分类失败（耗时=${SystemClock.elapsedRealtime() - startedAt}ms）", e)
            null
        }
    }

    /**
     * 模型未加载时的降级处理
     *
     * 原实现返回"随机场景 + 随机置信度"，会导致：
     *   1. 场景标签每秒乱跳
     *   2. ParameterManager.applySceneParams() 跟着乱套用参数预设
     *      （风景提饱和、人像压对比…），肉眼可见地表现为曝光/色彩抖动
     *   3. 用户以为识别"在工作"，实际上是噪声
     *
     * 因此改为返回 UNKNOWN：没有模型就诚实地什么都不识别，
     * 这样下游 applySceneParams(UNKNOWN) 会套用零调整的默认参数，
     * 不会干扰用户手动调节。接入真实 .tflite 模型后本分支不再触发。
     */
    private fun simulateClassification(): SceneResult {
        if (!mockModeWarned) {
            mockModeWarned = true
            Log.w(TAG, "未加载 $MODEL_FILE，场景识别处于降级模式：所有帧均返回 UNKNOWN，" +
                    "不会产生任何场景结论，下游也不会套用任何场景参数（这是预期行为，不是故障）")
        }
        Log.v(TAG, "降级模式返回: UNKNOWN")
        return SceneResult(SceneType.UNKNOWN, 0f)
    }

    /**
     * 释放资源
     */
    fun close() {
        // 先摘掉引用再释放：即使释放过程抛异常，本类也不会再拿到一个已释放的实例去推理。
        // 分析线程若正在推理，ModelRunner 内部的锁会保证等到它结束（M1-03）。
        val runnerRef = runner
        runner = null
        try {
            runnerRef?.close()
            Log.d(TAG, "场景分类器资源已释放（${runnerRef?.summary() ?: "本次未加载模型"}）")
        } catch (e: Throwable) {
            Log.e(TAG, "释放资源失败", e)
        }
    }
}
