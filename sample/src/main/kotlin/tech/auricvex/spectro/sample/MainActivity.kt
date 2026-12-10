package tech.auricvex.spectro.sample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import tech.auricvex.spectro.Formality
import tech.auricvex.spectro.GreetError
import tech.auricvex.spectro.Greeter
import tech.auricvex.spectro.greet

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                GreetingScreen()
            }
        }
    }
}

// @Composable functions use PascalCase by Compose convention; ktlint 1.5's
// function-naming flags them, so this one is suppressed, not renamed.
@Suppress("ktlint:standard:function-naming")
@Composable
fun GreetingScreen() {
    var name by remember { mutableStateOf("Ade") }
    var message by remember { mutableStateOf("") }
    var served by remember { mutableIntStateOf(0) }
    val greeter = remember { Greeter(Formality.Formal) }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Library sample", style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Name") },
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = {
            message =
                try {
                    greet(name).message
                } catch (error: GreetError) {
                    "Error: ${error.message}"
                }
        }) {
            Text("Greet (casual)")
        }
        Button(onClick = {
            message =
                try {
                    val greeting = greeter.greet(name)
                    served = greeter.greetingsServed
                    greeting.message
                } catch (error: GreetError) {
                    "Error: ${error.message}"
                }
        }) {
            Text("Greet (formal, via Greeter)")
        }
        if (message.isNotEmpty()) {
            Text(message, style = MaterialTheme.typography.bodyLarge)
        }
        if (served > 0) {
            Text("Greetings served: $served")
        }
    }
}
