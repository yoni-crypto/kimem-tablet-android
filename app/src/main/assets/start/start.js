// The app's own first screen: how this device works (join the Main, be the Main, or kimem.app).
// Everything after it is kimem.app's own pages. Talks to Android through window.KimemShell; Android
// answers through window.__shell(event).
"use strict";

const T = {
  am: {
    "This is the Main: installing restarts Kimem here and the other devices wait about a minute. Best after closing.": "ይህ ዋናው ነው፤ መጫኑ ቅመምን እዚህ እንደገና ያስጀምራል፣ ሌሎቹ መሣሪያዎችም አንድ ደቂቃ ያህል ይጠብቃሉ። ከተዘጋ በኋላ ቢሆን ይመረጣል።",
    "Check for updates": "ዝማኔ ፈልግ",
    "Checking…": "በመፈለግ ላይ…",
    "Downloading the update: {done} of {total} MB": "ዝማኔውን በማውረድ ላይ፦ ከ{total} ሜባ {done}",
    "Kimem is up to date.": "ቅመም የቅርብ ጊዜው ነው።",
    "Can't reach kimem.app. Check the internet and try again.": "kimem.app ማግኘት አልተቻለም። ኢንተርኔቱን አረጋግጠው እንደገና ይሞክሩ።",
    "The update didn't download. Try again.": "ዝማኔው አልወረደም። እንደገና ይሞክሩ።",
    "Connection lost. Trying again…": "ግንኙነቱ ተቋርጧል። እንደገና በመሞከር ላይ…",
    "First it downloads Kimem for the Main (about 53 MB, once). Best on Wi-Fi.": "መጀመሪያ ለዋናው ቅመምን ያወርዳል (53 ሜባ ገደማ፣ አንድ ጊዜ)። በዋይፋይ ቢሆን ይመረጣል።",
    "Downloading the full Kimem app": "ሙሉውን የቅመም መተግበሪያ በማውረድ ላይ",
    "{done} of {total} MB": "ከ{total} ሜባ {done}",
    "Starting…": "በመጀመር ላይ…",
    "Only the Main needs it. Keep Kimem open and the device on charge; if the internet drops, it carries on by itself.": "የሚያስፈልገው ዋናው ብቻ ነው። ቅመምን ክፍት ያድርጉ፣ መሣሪያውም ቻርጅ ላይ ይሁን፤ ኢንተርኔቱ ቢቋረጥ በራሱ ይቀጥላል።",
    "Downloaded. Android now asks to install it: tap Install, then Open.": "ወርዷል። አሁን አንድሮይድ መጫን ይጠይቃል፤ ጫን ይንኩ፣ ከዚያ ክፈት።",
    "The download stopped. Check the internet and tap Make this the Main again: it carries on where it stopped.": "ማውረዱ ቆሟል። ኢንተርኔቱን አረጋግጠው ይህን ዋና አድርግ እንደገና ይንኩ፤ ካቆመበት ይቀጥላል።",
    "That address is this device. Type the Main's address, or go back and pick Make this the Main.": "ያ አድራሻ ይህ መሣሪያ ራሱ ነው። የዋናውን አድራሻ ይጻፉ፣ ወይም ወደ ኋላ ተመልሰው ይህን ዋና ያድርጉት የሚለውን ይምረጡ።",
    "{name} is on this Wi-Fi, but can't be reached": "{name} በዚህ ዋይፋይ ላይ አለ፤ ግን ማግኘት አልተቻለም",
    "The Main is on this Wi-Fi, but can't be reached": "ዋናው በዚህ ዋይፋይ ላይ አለ፤ ግን ማግኘት አልተቻለም",
    "{name} isn't answering": "{name} መልስ አልሰጠም",
    "The Main isn't answering": "ዋናው መልስ አልሰጠም",
    "Wait a minute: if the Main just reconnected to the Wi-Fi, Kimem finds it again by itself. Still nothing? Turn Wi-Fi off and on again on both devices. If that doesn't help, this Wi-Fi keeps devices apart: turn on the hotspot on the Main and join it from this device.": "ትንሽ ይጠብቁ፤ ዋናው ከዋይፋዩ ጋር እንደገና ከተገናኘ ቅመም በራሱ ያገኘዋል። አሁንም ካልተገኘ በሁለቱም መሣሪያዎች ላይ ዋይፋይን አጥፍተው እንደገና ያብሩ። ይህ ካልረዳ ይህ ዋይፋይ መሣሪያዎችን ያለያያል፤ በዋናው ላይ ሆትስፖቱን ያብሩና ከዚህ መሣሪያ ይቀላቀሉት።",
    "The Main isn't showing up on this Wi-Fi": "ዋናው በዚህ ዋይፋይ ላይ አልታየም",
    "Check that Kimem is open on the Main and that it's on this same Wi-Fi. If it is, turn Wi-Fi off and on again on both devices: some routers stop devices from seeing each other until they reconnect.": "ቅመም በዋናው ላይ መከፈቱንና በዚሁ ዋይፋይ ላይ መሆኑን ያረጋግጡ። ከሆነ በሁለቱም መሣሪያዎች ላይ ዋይፋይን አጥፍተው እንደገና ያብሩ፤ አንዳንድ ራውተሮች መሣሪያዎች እንደገና እስኪገናኙ ድረስ እርስ በርስ እንዳይተያዩ ያደርጋሉ።",
    "This Wi-Fi keeps devices apart, so they can't connect to each other. Turn on the hotspot on the Main, then join it from this device.": "ይህ ዋይፋይ መሣሪያዎችን ያለያያል፤ እርስ በርስ መገናኘት አይችሉም። በዋናው ላይ ሆትስፖቱን ያብሩ፣ ከዚያ ከዚህ መሣሪያ ይቀላቀሉት።",
    "Join the Main's hotspot": "የዋናውን ሆትስፖት ይቀላቀሉ",
    Privacy: "ግላዊነት",
    Terms: "ውሎች",
    "This device is the Main. If you pick something else, Kimem stops running here and the other devices lose it until you make it the Main again.": "ይህ መሣሪያ ዋናው ነው። ሌላ ከመረጡ ቅመም እዚህ መሥራቱን ያቆማል፤ እንደገና ዋና እስኪያደርጉት ድረስ ሌሎቹ መሣሪያዎች አያገኙትም።",
    "How will this device work?": "ይህ መሣሪያ እንዴት ይሥራ?",
    "Pick once. You can change it later from this screen.": "አንዴ ይምረጡ። በኋላ ከዚህ ገጽ መቀየር ይቻላል።",
    "Join the Main": "ከዋናው ጋር ይገናኙ",
    "Use the Main's screens over the Wi-Fi. For waiters, the kitchen, the bar and the cashier.": "የዋናውን ገጾች በዋይፋይ ይጠቀሙ። ለአስተናጋጆች፣ ለወጥ ቤት፣ ለባር እና ለገንዘብ ተቀባይ።",
    "Make this the Main": "ይህን ዋና አድርግ",
    "Kimem runs on this device and the others connect to it. Pick the one that stays on and plugged in all day.": "ቅመም በዚህ መሣሪያ ላይ ይሠራል፣ ሌሎቹም ከሱ ጋር ይገናኛሉ። ቀኑን ሙሉ በርቶ ቻርጅ ላይ የሚቆየውን ይምረጡ።",
    "Use kimem.app": "kimem.app ይጠቀሙ",
    "Over the internet, with no Main. The same as opening Kimem in Chrome.": "በኢንተርኔት፣ ያለ ዋና። ቅመምን በክሮም እንደ መክፈት ነው።",
    "Back": "ተመለስ",
    "Find the Main": "ዋናውን ፈልግ",
    "Searching for the Main on this Wi-Fi…": "በዚህ ዋይፋይ ላይ ዋናውን በመፈለግ ላይ…",
    "Nothing found? On the Main, open Kimem: its address is on the screen. Type it here.": "ምንም አልተገኘም? በዋናው ላይ ቅመምን ይክፈቱ፤ አድራሻው ገጹ ላይ አለ። እዚህ ይጻፉት።",
    "The Main's address": "የዋናው አድራሻ",
    "Connect": "አገናኝ",
    "Scan the Main's QR code": "የዋናውን QR ኮድ ይቃኙ",
    "That QR code isn't a Kimem Main. Scan the one on the Main's screen.": "ይህ QR ኮድ የቅመም ዋና አይደለም። በዋናው ገጽ ላይ ያለውን ይቃኙ።",
    "Keep it plugged in and switched on all through service. If it goes off, the other devices wait until it's back.": "በሥራ ሰዓት ሁሉ ቻርጅ ላይ እና በርቶ ያቆዩት። ከጠፋ ሌሎቹ መሣሪያዎች እስኪመለስ ይጠብቃሉ።",
    "The first time it needs internet for a few minutes: you'll type the 6-digit code from kimem.app → Settings → Kimem Box.": "የመጀመሪያው ጊዜ ለጥቂት ደቂቃዎች ኢንተርኔት ያስፈልገዋል፤ ከ kimem.app → ማስተካከያ → ቅመም ቦክስ የሚገኘውን ባለ 6 አሃዝ ኮድ ይጽፋሉ።",
    "After that it works with no internet. It sends the day to kimem.app whenever the internet is there.": "ከዚያ በኋላ ያለ ኢንተርኔት ይሠራል። ኢንተርኔት ሲኖር የቀኑን ሥራ ወደ kimem.app ይልካል።",
    "On Wi-Fi: {name}": "ዋይፋይ፦ {name}",
    "Connected to Wi-Fi.": "ከዋይፋይ ጋር ተገናኝቷል።",
    "Not on Wi-Fi. Join the restaurant's Wi-Fi or the Main's hotspot first.": "ዋይፋይ ላይ አይደለም። መጀመሪያ የምግብ ቤቱን ዋይፋይ ወይም የዋናውን ሆትስፖት ይቀላቀሉ።",
    "Connecting…": "በማገናኘት ላይ…",
    "No Kimem at that address. Check the numbers on the Main's screen.": "በዚያ አድራሻ ቅመም የለም። በዋናው ገጽ ላይ ያሉትን ቁጥሮች ያረጋግጡ።",
    "The Main isn't answering. Check it's switched on and on the same Wi-Fi, then try again.": "ዋናው ምላሽ አይሰጥም። በርቶ መሆኑን እና በዚሁ ዋይፋይ ላይ መሆኑን ያረጋግጡ፣ ከዚያ እንደገና ይሞክሩ።",
    "This device can't be the Main: it needs a 64-bit Android with at least 3 GB of memory. It can join the Main.": "ይህ መሣሪያ ዋና መሆን አይችልም፤ ቢያንስ 3 GB ሚሞሪ ያለው 64-bit አንድሮይድ ያስፈልጋል። ከዋናው ጋር መገናኘት ይችላል።",
    "Back to {name}": "ወደ {name} ተመለስ",
    "kimem.app": "kimem.app",
    "this device's Kimem": "የዚህ መሣሪያ ቅመም",
  },
  om: {
    "This is the Main: installing restarts Kimem here and the other devices wait about a minute. Best after closing.": "Kun Isa Ijooti: fe'uun Kimem as irra deebisee jalqabsiisa, meeshaaleen biroo daqiiqaa tokko eegu. Erga cufamee booda yoo ta'e wayya.",
    "Check for updates": "Haaromsa barbaadi",
    "Checking…": "Barbaadaa jira…",
    "Downloading the update: {done} of {total} MB": "Haaromsa buusaa jira: MB {total} keessaa {done}",
    "Kimem is up to date.": "Kimem kan haaraadha.",
    "Can't reach kimem.app. Check the internet and try again.": "kimem.app argachuun hin danda'amne. Interneetii mirkaneessiitii irra deebi'ii yaali.",
    "The update didn't download. Try again.": "Haaromsi hin buune. Irra deebi'ii yaali.",
    "Connection lost. Trying again…": "Walqunnaminni citeera. Irra deebi'ee yaalaa jira…",
    "First it downloads Kimem for the Main (about 53 MB, once). Best on Wi-Fi.": "Jalqaba Kimem Ijoof ni buusa (gara 53 MB, al tokko). Wi-Fi irratti wayya.",
    "Downloading the full Kimem app": "Appii Kimem guutuu buusaa jira",
    "{done} of {total} MB": "MB {total} keessaa {done}",
    "Starting…": "Jalqabaa jira…",
    "Only the Main needs it. Keep Kimem open and the device on charge; if the internet drops, it carries on by itself.": "Kan isa barbaachisu Ijoo qofa. Kimem banaa dhiisaa, meeshaan chaarjii irra haa jiraatu; interneetiin yoo citee ofumaan itti fufa.",
    "Downloaded. Android now asks to install it: tap Install, then Open.": "Bu'eera. Amma Android fe'uuf gaafata: Install tuqaa, achiis Open.",
    "The download stopped. Check the internet and tap Make this the Main again: it carries on where it stopped.": "Buusuun dhaabbate. Interneetii mirkaneessaatii Kana Ijoo godhi irra deebi'aa tuqaa: bakka itti dhaabbaterraa itti fufa.",
    "That address is this device. Type the Main's address, or go back and pick Make this the Main.": "Teessoon sun meeshaa kana mataa isaati. Teessoo Isa Ijoo barreessi, ykn duubatti deebi'iitii Kana Isa Ijoo godhi filadhu.",
    "{name} is on this Wi-Fi, but can't be reached": "{name} Wi-Fi kana irra jira, garuu argachuun hin danda'amne",
    "The Main is on this Wi-Fi, but can't be reached": "Isa Ijoon Wi-Fi kana irra jira, garuu argachuun hin danda'amne",
    "{name} isn't answering": "{name} deebii hin kennu",
    "The Main isn't answering": "Isa Ijoo deebii hin kennu",
    "Wait a minute: if the Main just reconnected to the Wi-Fi, Kimem finds it again by itself. Still nothing? Turn Wi-Fi off and on again on both devices. If that doesn't help, this Wi-Fi keeps devices apart: turn on the hotspot on the Main and join it from this device.": "Daqiiqaa tokko eegaa: Isa Ijoon Wi-Fi'tti irra deebi'ee yoo walitti hidhame, Kimem ofumaan irra deebi'ee argata. Ammas yoo hin argamne, meeshaalee lamaan irratti Wi-Fi cufaatii irra deebisaa banaa. Kun yoo hin gargaarre, Wi-Fi'n kun meeshaalee wal irraa fageessa: Isa Ijoo irratti hotspot banaa, achiis meeshaa kana irraa seenaa.",
    "The Main isn't showing up on this Wi-Fi": "Isa Ijoon Wi-Fi kana irratti hin mul'anne",
    "Check that Kimem is open on the Main and that it's on this same Wi-Fi. If it is, turn Wi-Fi off and on again on both devices: some routers stop devices from seeing each other until they reconnect.": "Kimem Isa Ijoo irratti banamuu fi Wi-Fi kana irra jiraachuu isaa mirkaneessaa. Yoo ta'e, meeshaalee lamaan irratti Wi-Fi cufaatii irra deebisaa banaa: routerri tokko tokko hanga meeshaaleen irra deebi'anii walitti hidhamanitti wal akka hin argine godhu.",
    "This Wi-Fi keeps devices apart, so they can't connect to each other. Turn on the hotspot on the Main, then join it from this device.": "Wi-Fi'n kun meeshaalee wal irraa fageessa; wal qunnamuu hin danda'an. Isa Ijoo irratti hotspot banaa, achiis meeshaa kana irraa seenaa.",
    "Join the Main's hotspot": "Hotspot Isa Ijoo seeni",
    Privacy: "Dhuunfaa",
    Terms: "Haalawwan",
    "This device is the Main. If you pick something else, Kimem stops running here and the other devices lose it until you make it the Main again.": "Meeshaan kun Isa Ijoo dha. Yoo waan biraa filattan, Kimem asitti hojjechuu dhaabata; hanga deebitanii Isa Ijoo gootanitti meeshaaleen biroo hin argatan.",
    "How will this device work?": "Meeshaan kun akkamitti hojjeta?",
    "Pick once. You can change it later from this screen.": "Al tokko filadhaa. Booda fuula kana irraa jijjiiruun ni danda'ama.",
    "Join the Main": "Isa Ijoo wajjin walqunnamaa",
    "Use the Main's screens over the Wi-Fi. For waiters, the kitchen, the bar and the cashier.": "Fuulota Isa Ijoo Wi-Fi irraan fayyadamaa. Tajaajiltootaaf, kushinaaf, baaraaf fi qarshii fudhataaf.",
    "Make this the Main": "Kana Isa Ijoo godhi",
    "Kimem runs on this device and the others connect to it. Pick the one that stays on and plugged in all day.": "Kimem meeshaa kana irratti hojjeta, kanneen biroonis isatti walqunnamu. Isa guyyaa guutuu banamee chaarjii irra turu filadhaa.",
    "Use kimem.app": "kimem.app fayyadamaa",
    "Over the internet, with no Main. The same as opening Kimem in Chrome.": "Interneetiin, Isa Ijoo malee. Kimem Chrome keessatti banuu wajjin tokko.",
    "Back": "Deebi'i",
    "Find the Main": "Isa Ijoo barbaadi",
    "Searching for the Main on this Wi-Fi…": "Wi-Fi kana irratti Isa Ijoo barbaadaa jira…",
    "Nothing found? On the Main, open Kimem: its address is on the screen. Type it here.": "Homtuu hin argamne? Isa Ijoo irratti Kimem bani: teessoon isaa fuula irra jira. Asitti barreessi.",
    "The Main's address": "Teessoo Isa Ijoo",
    "Connect": "Walqunnamsiisi",
    "Scan the Main's QR code": "QR koodii Isa Ijoo iskaanii godhaa",
    "That QR code isn't a Kimem Main. Scan the one on the Main's screen.": "QR koodiin kun kan Kimem Isa Ijoo miti. Isa fuula Isa Ijoo irra jiru iskaanii godhaa.",
    "Keep it plugged in and switched on all through service. If it goes off, the other devices wait until it's back.": "Yeroo tajaajilaa guutuu chaarjii irratti fi banamee haa turu. Yoo dhaame, meeshaaleen biroo hanga inni deebi'utti eegu.",
    "The first time it needs internet for a few minutes: you'll type the 6-digit code from kimem.app → Settings → Kimem Box.": "Yeroo jalqabaa daqiiqaa muraasaaf interneetii barbaada: koodii lakkoofsa 6 kimem.app → Qindaa'ina → Kimem Box irraa barreessitu.",
    "After that it works with no internet. It sends the day to kimem.app whenever the internet is there.": "Sana booda interneetii malee hojjeta. Yeroo interneetiin jiru hojii guyyaa kimem.app tti erga.",
    "On Wi-Fi: {name}": "Wi-Fi: {name}",
    "Connected to Wi-Fi.": "Wi-Fi'n wal qunnameera.",
    "Not on Wi-Fi. Join the restaurant's Wi-Fi or the Main's hotspot first.": "Wi-Fi irra hin jiru. Dura Wi-Fi mana nyaataa ykn hotspot Isa Ijoo seenaa.",
    "Connecting…": "Walqunnamsiisaa jira…",
    "No Kimem at that address. Check the numbers on the Main's screen.": "Teessoo sana irratti Kimem hin jiru. Lakkoofsota fuula Isa Ijoo irra jiran mirkaneessaa.",
    "The Main isn't answering. Check it's switched on and on the same Wi-Fi, then try again.": "Isa Ijoo deebii hin kennu. Banamee jiraachuu fi Wi-Fi kana irra jiraachuu mirkaneessaa, sana booda ammas yaalaa.",
    "This device can't be the Main: it needs a 64-bit Android with at least 3 GB of memory. It can join the Main.": "Meeshaan kun Isa Ijoo ta'uu hin danda'u: Android 64-bit yoo xiqqaate 3 GB qabu barbaachisa. Isa Ijoo wajjin walqunnamuu ni danda'a.",
    "Back to {name}": "Gara {name} deebi'i",
    "kimem.app": "kimem.app",
    "this device's Kimem": "Kimem meeshaa kanaa",
  },
  ti: {
    "This is the Main: installing restarts Kimem here and the other devices wait about a minute. Best after closing.": "እዚ እቲ ቀንዲ እዩ፤ ምጽዓኑ ንቅመም ኣብዚ ደጊሙ የጀምሮ፣ ካልኦት መሳርሒታት ድማ ኣስታት ሓንቲ ደቒቕ ይጽበዩ። ድሕሪ ምዕጻው እንተኾነ ይሓይሽ።",
    "Check for updates": "ሓድሽ ስሪት ድለ",
    "Checking…": "ይደሊ ኣሎ…",
    "Downloading the update: {done} of {total} MB": "ሓድሽ ስሪት ይወርድ ኣሎ፦ ካብ {total} ሜባ {done}",
    "Kimem is up to date.": "ቅመም ሓድሽ እዩ።",
    "Can't reach kimem.app. Check the internet and try again.": "kimem.app ክርከብ ኣይከኣለን። ኢንተርነት ኣረጋግጹ እሞ ደጊምኩም ፈትኑ።",
    "The update didn't download. Try again.": "ሓድሽ ስሪት ኣይወረደን። ደጊምኩም ፈትኑ።",
    "Connection lost. Trying again…": "ርክብ ተቋሪጹ። እንደገና ይፍትን ኣሎ…",
    "First it downloads Kimem for the Main (about 53 MB, once). Best on Wi-Fi.": "መጀመርታ ንቀንዲ ቅመም የውርድ (ኣስታት 53 ሜባ፣ ሓንሳብ)። ብዋይፋይ ይሓይሽ።",
    "Downloading the full Kimem app": "ምሉእ ናይ ቅመም መተግበሪ ይወርድ ኣሎ",
    "{done} of {total} MB": "ካብ {total} ሜባ {done}",
    "Starting…": "ይጅምር ኣሎ…",
    "Only the Main needs it. Keep Kimem open and the device on charge; if the internet drops, it carries on by itself.": "ዘድልዮ ቀንዲ ጥራይ እዩ። ቅመም ክፉት ግደፉ፣ መሳርሒውን ኣብ ቻርጅ ይኹን፤ ኢንተርነት እንተ ተቋሪጹ ባዕሉ ይቕጽል።",
    "Downloaded. Android now asks to install it: tap Install, then Open.": "ወሪዱ። ሕጂ ኣንድሮይድ ክጽዕኖ ይሓትት፤ ኣጽዕን ጠውቑ፣ ድሕሪኡ ክፈት።",
    "The download stopped. Check the internet and tap Make this the Main again: it carries on where it stopped.": "ምውራድ ደው ኢሉ። ኢንተርነት ኣረጋጊጽኩም ነዚ ቀንዲ ግበሮ እንደገና ጠውቑ፤ ካብ ዝኣተወሉ ይቕጽል።",
    "That address is this device. Type the Main's address, or go back and pick Make this the Main.": "እቲ ኣድራሻ እዚ መሳርሒ ባዕሉ እዩ። ኣድራሻ እቲ ቀንዲ ጸሓፉ፣ ወይ ንድሕሪት ተመሊስኩም ነዚ ቀንዲ ግበሮ ዝብል ምረጹ።",
    "{name} is on this Wi-Fi, but can't be reached": "{name} ኣብዚ ዋይፋይ ኣሎ፤ ግን ክርከብ ኣይከኣለን",
    "The Main is on this Wi-Fi, but can't be reached": "እቲ ቀንዲ ኣብዚ ዋይፋይ ኣሎ፤ ግን ክርከብ ኣይከኣለን",
    "{name} isn't answering": "{name} መልሲ ኣይህብን ዘሎ",
    "The Main isn't answering": "እቲ ቀንዲ መልሲ ኣይህብን ዘሎ",
    "Wait a minute: if the Main just reconnected to the Wi-Fi, Kimem finds it again by itself. Still nothing? Turn Wi-Fi off and on again on both devices. If that doesn't help, this Wi-Fi keeps devices apart: turn on the hotspot on the Main and join it from this device.": "ቁሩብ ተጸበዩ፤ እቲ ቀንዲ ምስ ዋይፋይ ዳግማይ እንተተራኺቡ ቅመም ባዕሉ ይረኽቦ። ሕጂ'ውን እንተዘይተረኺቡ ኣብ ክልቲኦም መሳርሒታት ዋይፋይ ኣጥፊእኩም መሊስኩም ኣወልዑ። እዚ እንተዘይሓጊዙ እዚ ዋይፋይ መሳርሒታት ይፈላልዮም፤ ኣብቲ ቀንዲ ሆትስፖት ኣወልዑ፣ ድሕሪኡ ካብዚ መሳርሒ ተጸንበርዎ።",
    "The Main isn't showing up on this Wi-Fi": "እቲ ቀንዲ ኣብዚ ዋይፋይ ኣይተራእየን",
    "Check that Kimem is open on the Main and that it's on this same Wi-Fi. If it is, turn Wi-Fi off and on again on both devices: some routers stop devices from seeing each other until they reconnect.": "ቅመም ኣብቲ ቀንዲ ክፉት ምዃኑን ኣብዚ ዋይፋይ ምህላዉን ኣረጋግጹ። እንተኾይኑ ኣብ ክልቲኦም መሳርሒታት ዋይፋይ ኣጥፊእኩም መሊስኩም ኣወልዑ፤ ገለ ራውተራት መሳርሒታት ደጊሞም ክሳብ ዝራኸቡ ንሓድሕዶም ከም ዘይረኣኣዩ ይገብሩ።",
    "This Wi-Fi keeps devices apart, so they can't connect to each other. Turn on the hotspot on the Main, then join it from this device.": "እዚ ዋይፋይ መሳርሒታት ይፈላልዮም፤ ንሓድሕዶም ክራኸቡ ኣይክእሉን። ኣብቲ ቀንዲ ሆትስፖት ኣወልዑ፣ ድሕሪኡ ካብዚ መሳርሒ ተጸንበርዎ።",
    "Join the Main's hotspot": "ሆትስፖት እቲ ቀንዲ ተጸንበሩ",
    Privacy: "ብሕትውና",
    Terms: "ውዕላት",
    "This device is the Main. If you pick something else, Kimem stops running here and the other devices lose it until you make it the Main again.": "እዚ መሳርሒ እቲ ቀንዲ እዩ። ካልእ እንተመሪጽኩም ቅመም ኣብዚ ምስራሕ የቋርጽ፤ ክሳብ ደጊምኩም ቀንዲ እትገብርዎ ካልኦት መሳርሒታት ኣይረኽብዎን።",
    "How will this device work?": "እዚ መሳርሒ ብኸመይ ይሰርሕ?",
    "Pick once. You can change it later from this screen.": "ሓንሳብ ምረጹ። ደሓር ካብዚ ገጽ ክቕየር ይኽእል።",
    "Join the Main": "ምስ እቲ ቀንዲ ተራኸቡ",
    "Use the Main's screens over the Wi-Fi. For waiters, the kitchen, the bar and the cashier.": "ገጻት እቲ ቀንዲ ብዋይፋይ ተጠቐሙ። ንኣሰርሕቲ፣ ንኽሽነ፣ ንባርን ንገንዘብ ተቐባልን።",
    "Make this the Main": "ነዚ ቀንዲ ግበሮ",
    "Kimem runs on this device and the others connect to it. Pick the one that stays on and plugged in all day.": "ቅመም ኣብዚ መሳርሒ ይሰርሕ፣ እቶም ካልኦት ድማ ምስኡ ይራኸቡ። እቲ ምሉእ መዓልቲ ተወሊዑ ቻርጅ ዝጸንሕ ምረጹ።",
    "Use kimem.app": "kimem.app ተጠቐሙ",
    "Over the internet, with no Main. The same as opening Kimem in Chrome.": "ብኢንተርነት፣ ብዘይ ቀንዲ። ቅመም ብክሮም ምኽፋት እዩ።",
    "Back": "ተመለስ",
    "Find the Main": "ነቲ ቀንዲ ድለዩ",
    "Searching for the Main on this Wi-Fi…": "ኣብዚ ዋይፋይ ነቲ ቀንዲ ይደሊ ኣሎ…",
    "Nothing found? On the Main, open Kimem: its address is on the screen. Type it here.": "ዋላ ሓደ ኣይተረኽበን? ኣብቲ ቀንዲ ቅመም ክፈቱ፤ ኣድራሻኡ ኣብ ገጹ ኣሎ። ኣብዚ ጽሓፍዎ።",
    "The Main's address": "ኣድራሻ እቲ ቀንዲ",
    "Connect": "ኣራኽብ",
    "Scan the Main's QR code": "ናይ እቲ ቀንዲ QR ኮድ ስካን ግበሩ",
    "That QR code isn't a Kimem Main. Scan the one on the Main's screen.": "እዚ QR ኮድ ናይ ቅመም ቀንዲ ኣይኮነን። ነቲ ኣብ ገጽ እቲ ቀንዲ ዘሎ ስካን ግበሩ።",
    "Keep it plugged in and switched on all through service. If it goes off, the other devices wait until it's back.": "ኣብ ግዜ ስራሕ ብሙሉኡ ቻርጅ ኣብ ልዕሊን ተወሊዑን ይጽናሕ። እንተጠፊኡ እቶም ካልኦት ክሳብ ዝምለስ ይጽበዩ።",
    "The first time it needs internet for a few minutes: you'll type the 6-digit code from kimem.app → Settings → Kimem Box.": "ናይ መጀመርታ ግዜ ንሒደት ደቓይቕ ኢንተርነት የድልዮ፤ ካብ kimem.app → ምትዕርራይ → ቅመም ቦክስ ዘሎ 6 ኣሃዝ ኮድ ትጽሕፉ።",
    "After that it works with no internet. It sends the day to kimem.app whenever the internet is there.": "ድሕሪኡ ብዘይ ኢንተርነት ይሰርሕ። ኢንተርነት ምስ ዝህሉ ስራሕ መዓልቲ ናብ kimem.app ይሰድድ።",
    "On Wi-Fi: {name}": "ዋይፋይ፦ {name}",
    "Connected to Wi-Fi.": "ምስ ዋይፋይ ተራኺቡ።",
    "Not on Wi-Fi. Join the restaurant's Wi-Fi or the Main's hotspot first.": "ኣብ ዋይፋይ የለን። መጀመርታ ዋይፋይ እቲ ቤት መግቢ ወይ ሆትስፖት እቲ ቀንዲ ተጸንበሩ።",
    "Connecting…": "የራኽብ ኣሎ…",
    "No Kimem at that address. Check the numbers on the Main's screen.": "ኣብቲ ኣድራሻ ቅመም የለን። ኣብ ገጽ እቲ ቀንዲ ዘለዉ ቁጽርታት ኣረጋግጹ።",
    "The Main isn't answering. Check it's switched on and on the same Wi-Fi, then try again.": "እቲ ቀንዲ መልሲ ኣይህብን። ተወሊዑ ምዃኑን ኣብዚ ዋይፋይ ምዃኑን ኣረጋግጹ፣ ደሓር እንደገና ፈትኑ።",
    "This device can't be the Main: it needs a 64-bit Android with at least 3 GB of memory. It can join the Main.": "እዚ መሳርሒ ቀንዲ ክኸውን ኣይክእልን፤ እንተወሓደ 3 GB ዘለዎ 64-bit ኣንድሮይድ የድሊ። ምስ እቲ ቀንዲ ክራኸብ ይኽእል።",
    "Back to {name}": "ናብ {name} ተመለስ",
    "kimem.app": "kimem.app",
    "this device's Kimem": "ቅመም ናይዚ መሳርሒ",
  },
};
const LANGS = [["en", "English"], ["am", "አማርኛ"], ["om", "Afaan Oromoo"], ["ti", "ትግርኛ"]];

const $ = (id) => document.getElementById(id);
const native = window.KimemShell;
const info = native ? JSON.parse(native.info()) : { canMain: true, mode: "", wifi: "", resume: null };
// Asked too early, the app answers "{}": ask again once the page is up, then redraw.
if (native && !("canMain" in info)) {
  setTimeout(() => {
    Object.assign(info, JSON.parse(native.info()));
    canMain();
    wifi();
    updateRow();
  }, 300);
}

function pickLang() {
  try {
    const saved = localStorage.getItem("lang");
    if (saved && (saved === "en" || T[saved])) return saved;
  } catch {}
  const l = (navigator.language || "en").slice(0, 2);
  return T[l] ? l : "en";
}
let lang = pickLang();
native?.lang?.(lang, false);
const t = (s, v = {}) => ((lang !== "en" && T[lang][s]) || s).replace(/\{(\w+)\}/g, (_, k) => v[k] ?? "");

function paint() {
  document.documentElement.lang = lang;
  for (const el of document.querySelectorAll("[data-t]")) el.textContent = t(el.dataset.t);
  $("langs").replaceChildren(
    ...LANGS.map(([code, name]) => {
      const b = document.createElement("button");
      b.textContent = name;
      b.lang = code;
      b.setAttribute("aria-pressed", String(code === lang));
      b.onclick = () => {
        lang = code;
        try {
          localStorage.setItem("lang", code);
        } catch {}
        // Kimem's pages open in the same language (and the app's bar speaks it).
        native?.lang?.(code, true);
        paint();
      };
      return b;
    }),
  );
  wifi();
  resume();
  mainWarn();
  canMain();
  renderFound();
}

// Nothing found after 20 s on Wi-Fi: say what to do instead of "Searching…" for ever. A router that
// keeps devices apart can block the Main's announcements too (Zuuuu, 10 and 11 Dec), so "blocked"
// never comes; turning Wi-Fi off and on on both cleared it.
let noneTimer = 0;
function show(id) {
  for (const v of document.querySelectorAll(".view")) v.hidden = v.id !== id;
  native?.look(id === "join");
  clearTimeout(noneTimer);
  $("none").hidden = true;
  if (id === "join") {
    setTimeout(() => $("addr").blur(), 0);
    noneTimer = setTimeout(() => {
      if (!found.length && $("apart").hidden && info.wifi) $("none").hidden = false;
    }, 20000);
  }
}

function wifi() {
  // Android hides the network's name from apps without location access; it says "Wi-Fi" then.
  $("wifi").textContent = info.wifi === "Wi-Fi" ? t("Connected to Wi-Fi.") : info.wifi ? t("On Wi-Fi: {name}", { name: info.wifi }) : t("Not on Wi-Fi. Join the restaurant's Wi-Fi or the Main's hotspot first.");
}

// Opened from Kimem (Back at its first page): a way straight back to where it was.
function resume() {
  const r = info.resume;
  $("resume").hidden = !r;
  if (r) $("resume-btn").textContent = t("Back to {name}", { name: r.name || t(r.mode === "main" ? "this device's Kimem" : "kimem.app") });
}

// On the Main itself: picking anything else stops Kimem here, so say so first.
function mainWarn() {
  $("main-warn").hidden = info.mode !== "main";
}

function canMain() {
  $("needs-full").hidden = !info.lite;
  $("main-no").hidden = info.canMain;
  $("main-no").textContent = t("This device can't be the Main: it needs a 64-bit Android with at least 3 GB of memory. It can join the Main.");
  $("main-go").disabled = !info.canMain;
}

let found = [];
function renderFound() {
  $("found").replaceChildren(
    ...found.map((h) => {
      const b = document.createElement("button");
      b.className = "row";
      const dot = document.createElement("span");
      dot.className = "dot";
      const txt = document.createElement("span");
      txt.className = "txt";
      const name = document.createElement("b");
      name.textContent = h.name;
      const where = document.createElement("small");
      where.textContent = h.host;
      txt.append(name, where);
      const chev = document.createElement("span");
      chev.className = "chev";
      chev.textContent = "›";
      b.append(dot, txt, chev);
      b.onclick = () => join(h.host, h.port, h.id, h.name);
      return b;
    }),
  );
}

function join(host, port, id, name) {
  $("join-err").hidden = true;
  const btn = document.querySelector("#by-address .btn");
  btn.disabled = true;
  btn.textContent = t("Connecting…");
  native?.join(host, Number(port) || 3300, id || "", name || "");
}

window.__shell = (raw) => {
  // The app sends each event as JSON text (evaluateJavascript with a quoted string).
  let e = raw;
  if (typeof raw === "string") {
    try {
      e = JSON.parse(raw);
    } catch {
      return;
    }
  }
  if (e.t === "found") {
    found = e.hubs || [];
    if (found.length) $("apart").hidden = true;
    if (found.length) $("none").hidden = true;
    renderFound();
  } else if (e.t === "blocked") {
    // The Main called out on this Wi-Fi but never answered: it just changed address (Summit, 11 Dec: .81 → .107),
    // or the router keeps devices apart (Zuuuu). Said as both, the first one fixes itself.
    if (found.length) return;
    $("apart-title").textContent = e.name ? t("{name} isn't answering", { name: e.name }) : t("The Main isn't answering");
    $("apart").hidden = false;
    $("none").hidden = true;
  } else if (e.t === "wifi") {
    info.wifi = e.name || "";
    wifi();
  } else if (e.t === "scanned") {
    // The Main's QR code is its address, e.g. http://192.168.1.7:3300 (IPv6 in brackets).
    const m = /^https?:\/\/(\[[^\]]+\]|[\w.-]+)(?::(\d+))?(\/|$)/i.exec(String(e.text || "").trim());
    if (!m) {
      $("join-err").hidden = false;
      $("join-err").textContent = t("That QR code isn't a Kimem Main. Scan the one on the Main's screen.");
      return;
    }
    $("addr").value = m[2] ? `${m[1]}:${m[2]}` : m[1];
    join(m[1], m[2] || 3300, "", "");
  } else if (e.t === "update") {
    const msg = $("upd-msg");
    const go = $("upd-go");
    go.disabled = e.state === "checking" || e.state === "downloading";
    const mb = (n) => (n / 1e6).toFixed(1);
    if (e.state === "checking") msg.textContent = t("Checking…");
    else if (e.state === "downloading") {
      const total = Number(e.total) || 0;
      if (total < 0) msg.textContent = t("Connection lost. Trying again…");
      else if (total) msg.textContent = `${t("Downloading the update: {done} of {total} MB", { done: mb(Number(e.done) || 0), total: mb(total) })} (${Math.floor(((Number(e.done) || 0) / total) * 100)}%)`;
      else msg.textContent = t("Starting…");
    } else if (e.state === "latest") msg.textContent = t("Kimem is up to date.");
    else if (e.state === "ready") msg.textContent = `${t("Downloaded. Android now asks to install it: tap Install, then Open.")}${info.mode === "main" ? ` ${t("This is the Main: installing restarts Kimem here and the other devices wait about a minute. Best after closing.")}` : ""}`;
    else if (e.state === "offline") msg.textContent = t("Can't reach kimem.app. Check the internet and try again.");
    else msg.textContent = t("The update didn't download. Try again.");
  } else if (e.t === "full") {
    // The small app on a device being made the Main: the full app coming down, with a real bar.
    const box = $("full");
    const bar = $("full-bar");
    $("main-no").hidden = true;
    box.hidden = false;
    $("main-go").disabled = e.state === "downloading";
    if (e.state === "downloading") {
      const total = Number(e.total) || 0;
      const done = Number(e.done) || 0;
      const mb = (n) => (n / 1e6).toFixed(1);
      if (total < 0) {
        // The connection dropped: the bar stays where it got to, it carries on by itself.
        $("full-text").textContent = t("Connection lost. Trying again…");
        $("full-pct").textContent = "";
        return;
      }
      bar.parentElement.classList.toggle("wait", !total);
      bar.style.width = total ? `${Math.min(100, (done / total) * 100).toFixed(1)}%` : "";
      $("full-text").textContent = total ? t("{done} of {total} MB", { done: mb(done), total: mb(total) }) : t("Starting…");
      $("full-pct").textContent = total ? `${Math.floor((done / total) * 100)}%` : "";
      $("full-note").textContent = t("Only the Main needs it. Keep Kimem open and the device on charge; if the internet drops, it carries on by itself.");
      $("main-go").textContent = t("Downloading the full Kimem app");
    } else if (e.state === "ready") {
      bar.parentElement.classList.remove("wait");
      bar.style.width = "100%";
      $("full-pct").textContent = "100%";
      $("full-text").textContent = "";
      $("full-note").textContent = t("Downloaded. Android now asks to install it: tap Install, then Open.");
      $("main-go").textContent = t("Make this the Main");
    } else {
      bar.parentElement.classList.remove("wait");
      $("full-note").textContent = t("The download stopped. Check the internet and tap Make this the Main again: it carries on where it stopped.");
      $("main-go").textContent = t("Make this the Main");
    }
  } else if (e.t === "join-failed") {
    const btn = document.querySelector("#by-address .btn");
    btn.disabled = false;
    btn.textContent = t("Connect");
    // "Keep it the Main" on the Main: nothing went wrong, nothing to say.
    if (e.why === "cancel") return;
    $("join-err").hidden = false;
    $("join-err").textContent =
      e.why === "self"
        ? t("That address is this device. Type the Main's address, or go back and pick Make this the Main.")
        : e.why === "unreachable"
        ? t("The Main isn't answering. Check it's switched on and on the same Wi-Fi, then try again.")
        : t("No Kimem at that address. Check the numbers on the Main's screen.");
    // Typed the right address and still nothing: most often the Wi-Fi keeps devices apart.
    if (e.why === "unreachable") {
      $("apart-title").textContent = t("The Main isn't answering");
      $("apart").hidden = false;
    }
  }
};

$("go-join").onclick = () => show("join");
$("go-main").onclick = () => show("main");
$("scan").onclick = () => {
  $("join-err").hidden = true;
  native?.scan?.();
};
$("apart-wifi").onclick = () => native?.wifiList?.();
$("none-wifi").onclick = () => native?.wifiList?.();
$("go-cloud").onclick = () => native?.useCloud();
$("main-go").onclick = () => native?.makeMain();
$("resume-btn").onclick = () => native?.resume();
for (const b of document.querySelectorAll("[data-back]")) b.onclick = () => show("choose");
$("by-address").onsubmit = (e) => {
  e.preventDefault();
  const raw = $("addr").value.trim().replace(/^https?:\/\//, "").replace(/\/.*$/, "");
  if (!raw) return;
  // [fe80::1%25wlan0]:3300 for IPv6; 192.168.1.2:3300 otherwise.
  const m = /^\[([^\]]+)\](?::(\d+))?$/.exec(raw) || /^([^:]+)(?::(\d+))?$/.exec(raw);
  const [host, port] = m ? [m[1], m[2] || ""] : [raw, ""];
  join(host, port, "", "");
};

paint();
// "Can't reach the Main" opens straight on finding it (Back shows the choices and "Back to …").
show(location.hash === "#join" || new URLSearchParams(location.search).get("go") === "join" ? "join" : "choose");

// The app's version and "Check for updates" (the app also updates by itself overnight on Wi-Fi).
function updateRow() {
  $("ver").textContent = info.version ? `Kimem ${info.version}` : "";
  $("upd-go").hidden = !native?.checkUpdate;
}
updateRow();
$("upd-go").addEventListener("click", () => native?.checkUpdate?.());
