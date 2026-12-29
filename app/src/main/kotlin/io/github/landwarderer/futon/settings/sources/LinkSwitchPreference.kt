package io.github.landwarderer.futon.settings.sources

import android.content.Context
import android.util.AttributeSet
import androidx.preference.PreferenceViewHolder
import androidx.preference.SwitchPreferenceCompat
import io.github.landwarderer.futon.R

class LinkSwitchPreference(context: Context, attrs: AttributeSet) : SwitchPreferenceCompat(context, attrs) {

    var onInfoClick: (() -> Unit)? = null

    init {
        widgetLayoutResource = R.layout.preference_widget_link_switch
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        holder.findViewById(R.id.link_info)?.apply {
            contentDescription = context.getString(R.string.link_setting_info, this@LinkSwitchPreference.title)
            setOnClickListener { onInfoClick?.invoke() }
        }
    }
}
