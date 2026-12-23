// Postman -> Pre-request Script. Environment me ye variables rakho (Current value bharo):
//   META_APP_SECRET (secret), pnid (seed wale clinic ka phone_number_id), phone (apna verified number, digits, jaise 919XXXXXXXXX)
//   text / reply_id request ke hisaab se
pm.variables.set("wamid", "wamid.TEST" + Date.now());   // har request pe naya, warna dedup ignore kar dega
const body = pm.variables.replaceIn(pm.request.body.raw);
const sig = CryptoJS.HmacSHA256(body, pm.environment.get("META_APP_SECRET")).toString(CryptoJS.enc.Hex);
pm.request.headers.upsert({ key: "X-Hub-Signature-256", value: "sha256=" + sig });
