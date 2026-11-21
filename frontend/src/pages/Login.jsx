import { useState } from "react";
import { login } from "../services/authService";
import { useNavigate } from "react-router-dom";


function Login(){

    const [email,setEmail] = useState("");
    const [password,setPassword] = useState("");

    const navigate = useNavigate();


    const handleLogin = async(e)=>{

        e.preventDefault();


        try{

            await login(
                email,
                password
            );


            alert("Login Successful");


            navigate("/");


        }
        catch(error){

            console.log(error);

            alert("Login Failed");

        }

    };


return(

<div>

<h1>
AIForge Login
</h1>


<form onSubmit={handleLogin}>


<input

type="email"

placeholder="Email"

value={email}

onChange={
(e)=>setEmail(e.target.value)
}

/>


<br/>


<input

type="password"

placeholder="Password"

value={password}

onChange={
(e)=>setPassword(e.target.value)
}

/>


<br/>


<button type="submit">

Login

</button>


</form>


</div>

)


}


export default Login;