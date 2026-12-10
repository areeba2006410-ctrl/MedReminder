#!/usr/bin/env kotlin


package com.example.medreminder

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddMedicineScreen(
    onBack: () -> Unit,
    onSave: (
        String, String, String, String, String, Boolean, Boolean
    ) -> Unit
) {
    var medicineName by remember { mutableStateOf("") }
    var dose by remember { mutableStateOf("500") }
    var unit by remember { mutableStateOf("mg") }
    var frequency by remember { mutableStateOf("Twice daily") }
    var morningTime by remember { mutableStateOf("8:00 AM") }
    var eveningTime by remember { mutableStateOf("8:00 PM") }
    var takeWithFood by remember { mutableStateOf(true) }
    var refillAlert by remember { mutableStateOf(true) }
    var unitMenu by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    val units = listOf("mg", "mcg", "g", "ml", "tablet", "capsule")
    val frequencies = listOf(
        "Once daily", "Twice daily", "As needed", "Weekly"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
    ) {
        TextButton(onClick = onBack) {
            Text("← Back")
        }

        Text(
            text = "Add medicine",
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold
        )

        Text(
            text = "Enter your medicine details and reminders.",
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(22.dp))

        OutlinedTextField(
            value = medicineName,
            onValueChange = {
                medicineName = it
                message = ""
            },
            label = { Text("Medicine name") },
            placeholder = { Text("e.g. Metformin") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp)
        )

        Spacer(Modifier.height(16.dp))

        Text("Dose", fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(6.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = dose,
                onValueChange = { dose = it },
                label = { Text("Amount") },
                singleLine = true,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp)
            )

            Box(modifier = Modifier.weight(1f)) {
                OutlinedButton(
                    onClick = { unitMenu = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(unit)
                    Spacer(Modifier.width(4.dp))
                    Text("⌄")
                }

                DropdownMenu(
                    expanded = unitMenu,
                    onDismissRequest = { unitMenu = false }
                ) {
                    units.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(option) },
                            onClick = {
                                unit = option
                                unitMenu = false
                            }
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(22.dp))

        Text("How often", fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))

        frequencies.forEach { option ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp),
                horizontalArrangement = Arrangement.Start
            ) {
                FilterChip(
                    selected = frequency == option,
                    onClick = { frequency = option },
                    label = { Text(option) }
                )
            }
        }

        Spacer(Modifier.height(18.dp))

        Text("Reminder times", fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))

        Text(
            text = "Enter the time or times prescribed for your medicine.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(8.dp))

        OutlinedTextField(
            value = morningTime,
            onValueChange = { morningTime = it },
            label = { Text("First reminder time") },
            placeholder = { Text("8:00 AM") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp)
        )

        if (frequency == "Twice daily") {
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = eveningTime,
                onValueChange = { eveningTime = it },
                label = { Text("Second reminder time") },
                placeholder = { Text("8:00 PM") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )
        }

        if (frequency == "Weekly") {
            Text(
                "Choose a weekly reminder time. Select the day in a future update.",
                style = MaterialTheme.typography.bodySmall
            )
        }

        Spacer(Modifier.height(18.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Take with food", fontWeight = FontWeight.Medium)
                        Text(
                            "Show this note in the reminder",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = takeWithFood,
                        onCheckedChange = { takeWithFood = it }
                    )
                }

                HorizontalDivider(Modifier.padding(vertical = 10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Refill alert", fontWeight = FontWeight.Medium)
                        Text(
                            "Remind me when 7 pills are left",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = refillAlert,
                        onCheckedChange = { refillAlert = it }
                    )
                }
            }
        }

        if (message.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = message,
                color = MaterialTheme.colorScheme.error
            )
        }

        Spacer(Modifier.height(22.dp))

        Button(
            onClick = {
                if (medicineName.isBlank()) {
                    message = "Please enter the medicine name."
                } else if (dose.isBlank() || dose.toDoubleOrNull() == null ||
                    dose.toDoubleOrNull()!! <= 0
                ) {
                    message = "Please enter a valid dose amount."
                } else if (morningTime.isBlank() ||
                    (frequency == "Twice daily" && eveningTime.isBlank())
                ) {
                    message = "Please enter the reminder time."
                } else {
                    onSave(
                        medicineName.trim(),
                        dose.trim(),
                        unit,
                        frequency,
                        if (frequency == "Twice daily") {
                            "$morningTime, $eveningTime"
                        } else {
                            morningTime
                        },
                        takeWithFood,
                        refillAlert
                    )
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text("Save medicine", fontSize = 16.sp)
        }

        Spacer(Modifier.height(16.dp))
    }
}
