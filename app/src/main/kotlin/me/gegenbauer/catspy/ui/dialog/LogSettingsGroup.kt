package me.gegenbauer.catspy.ui.dialog

import kotlinx.coroutines.CoroutineScope
import me.gegenbauer.catspy.configuration.SettingsContainer
import me.gegenbauer.catspy.configuration.SettingsManager
import me.gegenbauer.catspy.java.ext.EMPTY_STRING
import me.gegenbauer.catspy.strings.STRINGS
import me.gegenbauer.catspy.view.panel.VerticalFlexibleWidthLayout
import me.gegenbauer.catspy.view.textpane.HintTextPane
import javax.swing.BorderFactory
import javax.swing.JCheckBox
import javax.swing.JPanel
import javax.swing.UIManager

class LogSettingsGroup(
    scope: CoroutineScope,
    container: SettingsContainer
) : BaseSettingsGroup(STRINGS.ui.log, scope, container) {

    override fun initGroup() {
        val savedValue = SettingsManager.settings.logSettings.indexEnabled

        val restartHint = HintTextPane().apply {
            foreground = UIManager.getColor("CatSpy.accent.red")
        }
        val indexCheckBox = JCheckBox(STRINGS.ui.logIndexEnabled).apply {
            isSelected = savedValue
            addActionListener {
                SettingsManager.updateSettings { logSettings.indexEnabled = isSelected }
                restartHint.setText(if (isSelected == savedValue) EMPTY_STRING else STRINGS.ui.logIndexRestartHint)
            }
        }
        val indexHint = HintTextPane().apply {
            text = STRINGS.ui.logIndexEnabledHint
            foreground = UIManager.getColor("Label.disabledForeground")
        }

        // Indent the description and restart hint under the checkbox label
        val indent = (indexCheckBox.icon?.iconWidth ?: 0) + indexCheckBox.iconTextGap
        val descriptionPanel = JPanel(VerticalFlexibleWidthLayout()).apply {
            border = BorderFactory.createEmptyBorder(0, indent, 0, 0)
            add(indexHint)
            add(restartHint)
        }
        val indexPanel = JPanel(VerticalFlexibleWidthLayout()).apply {
            add(indexCheckBox)
            add(descriptionPanel)
        }

        addFullRow(indexPanel)
        end()
    }
}
