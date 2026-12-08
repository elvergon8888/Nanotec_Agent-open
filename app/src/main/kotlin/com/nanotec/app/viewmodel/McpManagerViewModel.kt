package com.nanotec.app.viewmodel

import androidx.lifecycle.ViewModel
import com.nanotec.app.mcp.McpManager
import com.nanotec.app.mcp.McpServerEntry
import com.nanotec.app.mcp.McpServerStatus
import kotlinx.coroutines.flow.StateFlow

class McpManagerViewModel(private val manager: McpManager) : ViewModel() {
    val servers: StateFlow<List<McpServerStatus>> = manager.servers
    val error: StateFlow<String?> = manager.error
    fun dismissError() = manager.dismissError()
    fun add(entry: McpServerEntry, token: String?) = manager.add(entry, token)
    fun remove(name: String) = manager.remove(name)
    fun setEnabled(name: String, enabled: Boolean) = manager.setEnabled(name, enabled)
    fun reconnect(name: String) = manager.reconnect(name)
}
