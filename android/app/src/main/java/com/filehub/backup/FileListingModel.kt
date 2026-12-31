package com.filehub.backup

import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*

/** Bounded, account-local folder cache; stale responses cannot replace another folder. */
class FileListingModel:ViewModel() {
    val sources=mutableStateOf<List<Source>>(emptyList())
    val entries=mutableStateOf<List<Entry>>(emptyList())
    val loading=mutableStateOf(false)
    val failed=mutableStateOf(false)
    val online=mutableStateOf(true)
    val lastUpdated = mutableStateOf<Long?>(null)
    private data class Listing(
        val sources: List<Source>,
        val entries: List<Entry>,
        val time: Long,
        val received: Long = System.currentTimeMillis(),
        val stale: Boolean = false,
    )
    private val cache=LinkedHashMap<Pair<String?,String>,Listing>(16,0.75f,true)
    private var displayed: Pair<String?, String>? = null
    internal fun displays(source: String, path: String) = displayed == (source to path)
    internal fun invalidateListings() = cache.clear()
    private var request:Job?=null
    fun load(source:String?,path:String,force:Boolean) {
        request?.cancel()
        val key=source to path
        displayed=key
        val saved=cache[key]
        sources.value=saved?.sources.orEmpty();entries.value=saved?.entries.orEmpty()
        lastUpdated.value = saved?.received
        failed.value = saved?.stale == true
        if(!force && saved!=null && !saved.stale && android.os.SystemClock.elapsedRealtime()-saved.time<60_000){
            loading.value=false
            online.value=true
            return
        }
        val recipient=Net.server to Net.user
        val client=Net.client;val base=Net.base()
        request=viewModelScope.launch {
            loading.value=true
            val result=withContext(Dispatchers.IO) {runCatching {
                fun json(path:String)=client.newCall(okhttp3.Request.Builder().url(base+path).build()).execute().use {check(it.isSuccessful);org.json.JSONObject(it.body!!.string())}
                if(source==null) {
                    val arr=json("/api/sources").getJSONArray("sources")
                    Listing((0 until arr.length()).map {val o=arr.getJSONObject(it);Source(o.getString("name"),o.optLong("total"),o.optLong("free"))},emptyList(),android.os.SystemClock.elapsedRealtime())
                }else {
                    val src=java.net.URLEncoder.encode(source,"UTF-8");val dir=java.net.URLEncoder.encode(path,"UTF-8")
                    val arr=json("/api/list?source=$src&path=$dir&sort=name&order=asc").getJSONArray("entries")
                    Listing(emptyList(),(0 until arr.length()).map {val o=arr.getJSONObject(it);Entry(o.getString("name"),o.optBoolean("isDir"),o.optLong("size"),o.optLong("modTime"), owner = o.optString("owner"))},android.os.SystemClock.elapsedRealtime())
                }
            }}
            ensureActive()
            if((Net.server to Net.user)!=recipient)return@launch
            result.onSuccess {listing->
                cache[key]=listing
                while(cache.size>12 || cache.size>1 && cache.values.sumOf {it.entries.size}>20_000)cache.remove(cache.keys.first())
                sources.value=listing.sources;entries.value=listing.entries
                lastUpdated.value = listing.received
            }
            if (result.isFailure && saved != null && cache[key] === saved) cache[key] = saved.copy(stale = true)
            failed.value=result.isFailure;online.value=result.isSuccess
            loading.value=false
        }
    }
}
