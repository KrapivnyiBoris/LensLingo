package com.example.lenslingo;

import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;

import com.example.lenslingo.data.local.PhotoStore;
import com.example.lenslingo.ui.home.HomeFragment;

public class MainActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        if (savedInstanceState == null) {
            getSupportFragmentManager()
                    .beginTransaction()
                    .replace(R.id.fragment_container, new HomeFragment())
                    .commit();
        }

        new Thread(() -> PhotoStore.cleanCache(getApplicationContext())).start();
    }
}