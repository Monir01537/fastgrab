package app.fastgrab.core

import app.fastgrab.engine.Candidate
import app.fastgrab.engine.MediaSniffer
import app.fastgrab.engine.PageMedia
import org.json.JSONObject
import org.json.JSONTokener

/** Asks an open page for its title and its players. */
object PageScript {
    const val CODE = """(function(){try{
var players=[];document.querySelectorAll('video,audio').forEach(function(e){
var box=e.getBoundingClientRect(),from=[e.currentSrc,e.src];
e.querySelectorAll('source').forEach(function(s){from.push(s.src)});
players.push({from:from,poster:e.poster||'',seconds:isFinite(e.duration)?e.duration:0,
height:Math.min(e.videoWidth||0,e.videoHeight||0),area:box.width*box.height,on:(!e.paused||e.currentTime>0)?1:0})});
var meta=function(n){var e=document.querySelector('meta[property="'+n+'"],meta[name="'+n+'"]');return e?e.content:''};
var named=meta('og:title'),shown=document.title,title=named&&(!shown||shown.indexOf(named)>=0)?named:shown;
return JSON.stringify({players:players,title:title,image:meta('og:image'),
named:[meta('og:video'),meta('og:video:url'),meta('og:video:secure_url')]})}catch(e){return '{}'}})()"""

    /** [answer] is what the page returned: text inside a JSON string. Nothing in it is trusted to make sense. */
    fun read(answer: String?, page: String, headers: Map<String, String>, seen: List<Candidate>): PageMedia {
        val data = runCatching { JSONObject(JSONTokener(answer.orEmpty()).nextValue() as String) }.getOrDefault(JSONObject())
        val players = data.optJSONArray("players")?.let { list -> (0 until list.length()).mapNotNull { list.optJSONObject(it) } }.orEmpty()
        // The one that runs, and of those the largest.
        val main = players.maxWithOrNull(compareBy({ it.optInt("on") }, { it.optDouble("area", 0.0) }))
        val named = ArrayList<Candidate>()
        fun add(url: String, playing: Boolean) {
            val kind = MediaSniffer.kindOf(url)
                ?: if (playing && url.startsWith("http")) Candidate.Kind.FILE else return
            named += seen.find { it.url == url }?.copy(playing = playing) ?: Candidate(url, kind, headers, playing)
        }
        main?.optJSONArray("from")?.let { from -> for (i in 0 until from.length()) add(from.optString(i), playing = true) }
        data.optJSONArray("named")?.let { list -> for (i in 0 until list.length()) add(list.optString(i), playing = false) }
        val image = listOf(main?.optString("poster").orEmpty(), data.optString("image")).firstOrNull { it.startsWith("http") }
        return PageMedia(
            page = page,
            title = data.optString("title").trim().take(200).ifEmpty { null },
            image = image,
            seconds = main?.optDouble("seconds", 0.0)?.takeIf { it.isFinite() } ?: 0.0,
            height = main?.optInt("height") ?: 0,
            headers = headers,
            candidates = (named + seen).distinctBy { it.url },
        )
    }
}
